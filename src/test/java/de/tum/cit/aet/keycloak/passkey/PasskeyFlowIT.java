package de.tum.cit.aet.keycloak.passkey;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.webauthn4j.data.AttestationConveyancePreference;
import com.webauthn4j.data.AuthenticatorAssertionResponse;
import com.webauthn4j.data.AuthenticatorAttestationResponse;
import com.webauthn4j.data.AuthenticatorSelectionCriteria;
import com.webauthn4j.data.PublicKeyCredential;
import com.webauthn4j.data.PublicKeyCredentialCreationOptions;
import com.webauthn4j.data.PublicKeyCredentialParameters;
import com.webauthn4j.data.PublicKeyCredentialRequestOptions;
import com.webauthn4j.data.PublicKeyCredentialRpEntity;
import com.webauthn4j.data.PublicKeyCredentialType;
import com.webauthn4j.data.PublicKeyCredentialUserEntity;
import com.webauthn4j.data.ResidentKeyRequirement;
import com.webauthn4j.data.UserVerificationRequirement;
import com.webauthn4j.data.attestation.statement.COSEAlgorithmIdentifier;
import com.webauthn4j.data.client.Origin;
import com.webauthn4j.data.client.challenge.DefaultChallenge;
import com.webauthn4j.test.authenticator.webauthn.WebAuthnAuthenticatorAdaptor;
import com.webauthn4j.test.authenticator.webauthn.NoneAttestationAuthenticator;
import com.webauthn4j.test.client.ClientPlatform;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end test: starts a real Keycloak with the built extension JAR and drives the
 * passkey endpoints with a software WebAuthn authenticator.
 * <p>
 * Runs in the Maven {@code integration-test} phase (needs Docker): {@code mvn verify -Dgpg.skip}.
 */
class PasskeyFlowIT {

    private static final String REALM = "test";
    private static final String CLIENT_ID = "spa";
    private static final String APP_ORIGIN = "http://localhost:3000";
    private static final String REDIRECT_URI = APP_ORIGIN + "/silent-check-sso.html";
    private static final String RP_ID = "localhost";
    private static final String USERNAME = "alice";
    private static final String PASSWORD = "alice-password";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();

    private static GenericContainer<?> keycloak;
    private static String baseUrl;

    @BeforeAll
    static void startKeycloak() {
        String jar = System.getProperty("passkey.jar");
        String version = System.getProperty("keycloak.version");
        assertNotNull(jar, "passkey.jar system property (set by maven-failsafe-plugin)");
        assertNotNull(version, "keycloak.version system property (set by maven-failsafe-plugin)");

        keycloak = new GenericContainer<>("quay.io/keycloak/keycloak:" + version)
                .withExposedPorts(8080)
                .withEnv("KC_BOOTSTRAP_ADMIN_USERNAME", "admin")
                .withEnv("KC_BOOTSTRAP_ADMIN_PASSWORD", "admin")
                .withCopyFileToContainer(MountableFile.forHostPath(jar), "/opt/keycloak/providers/passkey.jar")
                .withCopyFileToContainer(MountableFile.forClasspathResource("test-realm.json"), "/opt/keycloak/data/import/test-realm.json")
                .withCommand("start-dev", "--import-realm")
                .waitingFor(Wait.forHttp("/realms/" + REALM).forPort(8080).withStartupTimeout(Duration.ofMinutes(5)));
        keycloak.start();
        baseUrl = "http://" + keycloak.getHost() + ":" + keycloak.getMappedPort(8080);
    }

    @AfterAll
    static void stopKeycloak() {
        if (keycloak != null) {
            // Keep the server log next to the test reports; it explains unexpected 4xx/5xx responses.
            try {
                Files.writeString(Path.of("target", "keycloak-it.log"), keycloak.getLogs());
            } catch (Exception ignored) {
                // The log is a debugging aid only.
            }
            keycloak.stop();
        }
    }

    // ---------------------------------------------------------------- health / challenge / CORS

    @Test
    void healthReportsExtensionAvailable() throws Exception {
        Result result = new Browser().get(passkeyUrl(CLIENT_ID, "health"));

        assertEquals(200, result.status());
        assertTrue(result.json().get("available").asBoolean());
        assertEquals("UP", result.json().get("status").asText());
        assertEquals(APP_ORIGIN, result.header("Access-Control-Allow-Origin"));
        assertEquals("true", result.header("Access-Control-Allow-Credentials"));
    }

    @Test
    void unknownClientIsRejected() throws Exception {
        Browser browser = new Browser();

        assertEquals(400, browser.get(passkeyUrl("no-such-client", "health")).status());
        assertEquals(400, browser.get(passkeyUrl("no-such-client", "challenge")).status());
    }

    @Test
    void challengeIsFreshOnEveryCall() throws Exception {
        Browser browser = new Browser();

        String first = browser.challenge();
        String second = browser.challenge();

        assertFalse(first.isBlank());
        assertNotEquals(first, second);
    }

    @Test
    void foreignOriginIsRefused() throws Exception {
        Result result = new Browser().send(HttpRequest.newBuilder(URI.create(passkeyUrl(CLIENT_ID, "health")))
                .header("Origin", "http://evil.example")
                .GET());

        assertEquals(403, result.status(), result.body());
        assertEquals(null, result.header("Access-Control-Allow-Origin"));
    }

    @Test
    void corsPreflightAllowsConfiguredWebOrigin() throws Exception {
        Browser browser = new Browser();

        Result preflight = browser.preflight(passkeyUrl(CLIENT_ID, "authenticate"), APP_ORIGIN);

        assertEquals(200, preflight.status());
        assertEquals(APP_ORIGIN, preflight.header("Access-Control-Allow-Origin"));
        assertEquals("true", preflight.header("Access-Control-Allow-Credentials"));
        assertTrue(preflight.header("Access-Control-Allow-Methods").contains("POST"));
    }

    // ---------------------------------------------------------------- happy path

    @Test
    void registeredPasskeyLogsInAndYieldsTokens() throws Exception {
        Device device = new Device();
        String accessToken = passwordGrantToken();
        String userId = subjectOf(accessToken);

        Result save = new Browser().register(device, accessToken, userId);
        assertEquals(201, save.status(), save.body());

        // A browser without any Keycloak session logs in with the passkey only.
        Browser browser = new Browser();
        Result login = browser.authenticate(device.assertion(browser.challenge()));

        assertEquals(204, login.status(), login.body());
        assertTrue(browser.cookies.containsKey("KEYCLOAK_IDENTITY"), "login cookie set, got " + browser.cookies.keySet());

        // The cookie-backed session is what check-sso uses: prompt=none must hand out a code ...
        Result authorize = browser.get(baseUrl + "/realms/" + REALM + "/protocol/openid-connect/auth"
                + "?client_id=" + CLIENT_ID
                + "&response_type=code&scope=openid&prompt=none"
                + "&redirect_uri=" + enc(REDIRECT_URI));
        assertEquals(302, authorize.status(), authorize.body());
        String location = authorize.header("Location");
        assertTrue(location.contains("code="), location);

        // ... which is exchanged for tokens of the passkey's owner.
        String code = location.replaceAll(".*[?&]code=([^&]+).*", "$1");
        Result token = browser.postForm(tokenUrl(), Map.of(
                "grant_type", "authorization_code",
                "client_id", CLIENT_ID,
                "code", code,
                "redirect_uri", REDIRECT_URI));
        assertEquals(200, token.status(), token.body());
        assertEquals(userId, subjectOf(token.json().get("access_token").asText()));
    }

    // ---------------------------------------------------------------- /save failures

    @Test
    void saveRequiresBearerToken() throws Exception {
        Device device = new Device();
        String userId = subjectOf(passwordGrantToken());

        Result save = new Browser().register(device, null, userId);

        assertEquals(401, save.status(), save.body());
    }

    @Test
    void saveRejectsReusedChallenge() throws Exception {
        Device device = new Device();
        String accessToken = passwordGrantToken();
        Browser browser = new Browser();
        Map<String, String> payload = device.registration(browser.challenge(), subjectOf(accessToken));

        Result first = browser.postJson(passkeyUrl(CLIENT_ID, "save"), payload, accessToken, APP_ORIGIN);
        Result replay = browser.postJson(passkeyUrl(CLIENT_ID, "save"), payload, accessToken, APP_ORIGIN);

        assertEquals(201, first.status(), first.body());
        assertRejectedChallenge(replay);
    }

    @Test
    void manyPasskeysWithTheSameDeviceNameCanBeSaved() throws Exception {
        // dave is used by this test only.
        String token = passwordGrantToken(REALM, CLIENT_ID, "dave", "dave-password");
        String userId = subjectOf(token);

        for (int i = 1; i <= 6; i++) {
            Browser browser = new Browser();
            Map<String, String> payload = new Device().registration(browser.challenge(), userId, "macOS - Chrome");
            Result save = browser.postJson(passkeyUrl(CLIENT_ID, "save"), payload, token, APP_ORIGIN);
            assertEquals(201, save.status(), "passkey #" + i + ": " + save.body());
        }
    }

    // ---------------------------------------------------------------- /authenticate failures

    @Test
    void unknownUserAndUnknownCredentialLookLikeAnInvalidPasskey() throws Exception {
        Device registered = registeredDevice();
        Device unregistered = new Device();
        // Creates a credential inside the authenticator without telling Keycloak about it.
        unregistered.registration(B64URL.encodeToString(new byte[32]), subjectOf(passwordGrantToken()));

        Browser first = new Browser();
        Map<String, String> unknownUser = new LinkedHashMap<>(registered.assertion(first.challenge()));
        unknownUser.put("userHandle", B64URL.encodeToString(UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8)));
        Result unknownUserLogin = first.authenticate(unknownUser);

        Browser second = new Browser();
        Result unknownCredentialLogin = second.authenticate(unregistered.assertion(second.challenge()));

        for (Result login : List.of(unknownUserLogin, unknownCredentialLogin)) {
            assertEquals(401, login.status(), login.body());
            assertEquals("Invalid passkey", login.json().get("errorMessage").asText());
        }
    }

    @Test
    void userLockedOutByBruteForceDetectionCannotLogInWithPasskey() throws Exception {
        // carol is used by this test only; the test realm locks a user after 3 failed password logins.
        Device device = new Device();
        String token = passwordGrantToken(REALM, CLIENT_ID, "carol", "carol-password");
        String userId = subjectOf(token);
        assertEquals(201, new Browser().register(device, token, userId).status());

        for (int i = 0; i < 5; i++) {
            Result wrongPassword = new Browser().postForm(tokenUrl(), Map.of(
                    "grant_type", "password", "client_id", CLIENT_ID, "username", "carol", "password", "wrong"));
            assertEquals("invalid_grant", wrongPassword.json().get("error").asText(), wrongPassword.body());
        }
        // Keycloak records failures asynchronously.
        long deadline = System.currentTimeMillis() + 15_000;
        while (!bruteForceStatus(userId).get("disabled").asBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(250);
        }
        assertTrue(bruteForceStatus(userId).get("disabled").asBoolean(), "user locked by brute-force detection");

        Browser browser = new Browser();
        Result login = browser.authenticate(device.assertion(browser.challenge()));

        assertEquals(401, login.status(), login.body());
        assertEquals("Invalid passkey", login.json().get("errorMessage").asText());
        assertFalse(browser.cookies.containsKey("KEYCLOAK_IDENTITY"));
    }

    @Test
    void invalidPasskeysAreNotCountedAsBruteForceFailures() throws Exception {
        // Same policy as Keycloak's own WebAuthn login. erin is used by this test only.
        Device device = new Device();
        String token = passwordGrantToken(REALM, CLIENT_ID, "erin", "erin-password");
        String userId = subjectOf(token);
        assertEquals(201, new Browser().register(device, token, userId).status());

        for (int i = 0; i < 4; i++) {
            Browser browser = new Browser();
            Map<String, String> payload = new LinkedHashMap<>(device.assertion(browser.challenge()));
            payload.put("signature", device.assertion(B64URL.encodeToString(new byte[32])).get("signature"));
            assertEquals(401, browser.authenticate(payload).status());
        }
        Thread.sleep(2_000); // give asynchronous failure recording a chance to happen

        assertEquals(0, bruteForceFailures(userId));
        Browser browser = new Browser();
        assertEquals(204, browser.authenticate(device.assertion(browser.challenge())).status());
    }

    @Test
    void authenticateRejectsReusedChallenge() throws Exception {
        Device device = registeredDevice();
        Browser browser = new Browser();
        Map<String, String> payload = device.assertion(browser.challenge());

        assertEquals(204, browser.authenticate(payload).status());
        assertRejectedChallenge(browser.authenticate(payload));
    }

    @Test
    void authenticateRejectsChallengeIssuedToAnotherBrowser() throws Exception {
        Device device = registeredDevice();
        String challengeOfOtherBrowser = new Browser().challenge();

        Browser browser = new Browser();
        Result login = browser.authenticate(device.assertion(challengeOfOtherBrowser));

        assertRejectedChallenge(login);
        assertFalse(browser.cookies.containsKey("KEYCLOAK_IDENTITY"));
    }

    @Test
    void authenticateRejectsTamperedSignature() throws Exception {
        Device device = registeredDevice();
        Browser browser = new Browser();
        Map<String, String> payload = new LinkedHashMap<>(device.assertion(browser.challenge()));
        // Signature of a different challenge: well-formed, but not valid for this request.
        payload.put("signature", device.assertion(B64URL.encodeToString(new byte[32])).get("signature"));

        Result login = browser.authenticate(payload);

        assertEquals(401, login.status(), login.body());
        assertEquals("Invalid passkey", login.json().get("errorMessage").asText());
        assertFalse(browser.cookies.containsKey("KEYCLOAK_IDENTITY"));
    }

    @Test
    void authenticateRejectsOriginThatIsNotAWebOrigin() throws Exception {
        Device device = registeredDevice();
        Browser browser = new Browser();
        Map<String, String> payload = device.assertion(browser.challenge());

        Result login = browser.postJson(passkeyUrl(CLIENT_ID, "authenticate"), payload, null, "http://evil.example");

        // Keycloak's CORS check turns any response for a non-allowed origin into 403.
        assertEquals(403, login.status(), login.body());
        assertFalse(browser.cookies.containsKey("KEYCLOAK_IDENTITY"));
    }

    @Test
    void authenticateRequiresUserHandle() throws Exception {
        Device device = registeredDevice();
        Browser browser = new Browser();
        Map<String, String> payload = new LinkedHashMap<>(device.assertion(browser.challenge()));
        payload.remove("userHandle");

        Result login = browser.authenticate(payload);

        assertEquals(400, login.status(), login.body());
        assertEquals("userHandle is required", login.json().get("errorMessage").asText());
    }

    @Test
    void pendingRequiredActionPreventsSilentLogin() throws Exception {
        // bob is used by this test only, so the required action cannot disturb the other tests.
        Device device = new Device();
        String bobToken = passwordGrantToken(REALM, CLIENT_ID, "bob", "bob-password");
        String bobId = subjectOf(bobToken);
        assertEquals(201, new Browser().register(device, bobToken, bobId).status());

        // An admin demands a password change before the next login.
        String adminToken = adminToken();
        Browser admin = new Browser();
        Result update = admin.send(HttpRequest.newBuilder(URI.create(baseUrl + "/admin/realms/" + REALM + "/users/" + bobId))
                .header("Authorization", "Bearer " + adminToken)
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString("{\"requiredActions\":[\"UPDATE_PASSWORD\"]}")));
        assertEquals(204, update.status(), update.body());

        Browser browser = new Browser();
        Result login = browser.authenticate(device.assertion(browser.challenge()));

        // Keycloak answers with its own HTML page for the required action instead of logging the user in.
        assertEquals(200, login.status(), login.body());
        assertTrue(login.header("Content-Type").startsWith("text/html"), login.header("Content-Type"));
        assertFalse(browser.cookies.containsKey("KEYCLOAK_IDENTITY"));

        Result authorize = browser.get(baseUrl + "/realms/" + REALM + "/protocol/openid-connect/auth"
                + "?client_id=" + CLIENT_ID + "&response_type=code&scope=openid&prompt=none&redirect_uri=" + enc(REDIRECT_URI));
        assertTrue(authorize.header("Location").contains("error=login_required"), authorize.header("Location"));
    }

    // ---------------------------------------------------------------- helpers

    /** Token of the bootstrap admin, for arranging and inspecting server state through the admin REST API. */
    private static String adminToken() throws Exception {
        HttpResponse<String> login = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/realms/master/protocol/openid-connect/token"))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString("grant_type=password&client_id=admin-cli&username=admin&password=admin"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, login.statusCode(), login.body());
        return JSON.readTree(login.body()).get("access_token").asText();
    }

    private static JsonNode bruteForceStatus(String userId) throws Exception {
        Result status = new Browser().send(HttpRequest.newBuilder(
                        URI.create(baseUrl + "/admin/realms/" + REALM + "/attack-detection/brute-force/users/" + userId))
                .header("Authorization", "Bearer " + adminToken())
                .GET());
        assertEquals(200, status.status(), status.body());
        return status.json();
    }

    private static int bruteForceFailures(String userId) throws Exception {
        return bruteForceStatus(userId).get("numFailures").asInt();
    }

    private static void assertRejectedChallenge(Result result) throws Exception {
        assertEquals(401, result.status(), result.body());
        assertEquals("Invalid or expired challenge", result.json().get("errorMessage").asText());
    }

    private static Device registeredDevice() throws Exception {
        Device device = new Device();
        String accessToken = passwordGrantToken();
        Result save = new Browser().register(device, accessToken, subjectOf(accessToken));
        assertEquals(201, save.status(), save.body());
        return device;
    }

    private static String passwordGrantToken() throws Exception {
        return passwordGrantToken(REALM, CLIENT_ID, USERNAME, PASSWORD);
    }

    private static String passwordGrantToken(String realm, String clientId, String username, String password) throws Exception {
        Result result = new Browser().postForm(baseUrl + "/realms/" + realm + "/protocol/openid-connect/token", Map.of(
                "grant_type", "password",
                "client_id", clientId,
                "username", username,
                "password", password,
                "scope", "openid"));
        assertEquals(200, result.status(), result.body());
        return result.json().get("access_token").asText();
    }

    private static String subjectOf(String jwt) throws Exception {
        byte[] payload = Base64.getUrlDecoder().decode(jwt.split("\\.")[1]);
        return JSON.readTree(payload).get("sub").asText();
    }

    private static String passkeyUrl(String clientId, String path) {
        return baseUrl + "/realms/" + REALM + "/passkey/" + clientId + "/" + path;
    }

    private static String tokenUrl() {
        return baseUrl + "/realms/" + REALM + "/protocol/openid-connect/token";
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private record Result(int status, String body, HttpResponse<String> raw) {

        JsonNode json() throws Exception {
            return JSON.readTree(body);
        }

        String header(String name) {
            return raw.headers().firstValue(name).orElse(null);
        }
    }

    /** A software passkey authenticator plus the browser WebAuthn API in front of it. */
    private static final class Device {

        private final ClientPlatform platform = new ClientPlatform(
                new Origin(APP_ORIGIN),
                new WebAuthnAuthenticatorAdaptor(new NoneAttestationAuthenticator()));

        /** {@code navigator.credentials.create()} mapped to the {@code /save} body. */
        Map<String, String> registration(String challenge, String userId) {
            return registration(challenge, userId, "Test device " + UUID.randomUUID());
        }

        Map<String, String> registration(String challenge, String userId, String deviceName) {
            PublicKeyCredential<AuthenticatorAttestationResponse, ?> credential = platform.create(
                    new PublicKeyCredentialCreationOptions(
                            new PublicKeyCredentialRpEntity(RP_ID, "Test"),
                            new PublicKeyCredentialUserEntity(userId.getBytes(StandardCharsets.UTF_8), USERNAME, USERNAME),
                            new DefaultChallenge(challenge),
                            List.of(new PublicKeyCredentialParameters(PublicKeyCredentialType.PUBLIC_KEY, COSEAlgorithmIdentifier.ES256)),
                            null,
                            null,
                            new AuthenticatorSelectionCriteria(null, ResidentKeyRequirement.REQUIRED, UserVerificationRequirement.REQUIRED),
                            AttestationConveyancePreference.NONE,
                            null));

            Map<String, String> body = new LinkedHashMap<>();
            body.put("deviceName", deviceName);
            body.put("credentialId", B64URL.encodeToString(credential.getRawId()));
            body.put("clientDataJSON", B64URL.encodeToString(credential.getResponse().getClientDataJSON()));
            body.put("attestationObject", B64URL.encodeToString(credential.getResponse().getAttestationObject()));
            body.put("challenge", challenge);
            return body;
        }

        /** {@code navigator.credentials.get()} mapped to the {@code /authenticate} body. */
        Map<String, String> assertion(String challenge) {
            PublicKeyCredential<AuthenticatorAssertionResponse, ?> credential = platform.get(
                    new PublicKeyCredentialRequestOptions(
                            new DefaultChallenge(challenge),
                            null,
                            RP_ID,
                            null,
                            UserVerificationRequirement.REQUIRED,
                            null));

            Map<String, String> body = new LinkedHashMap<>();
            body.put("credentialId", B64URL.encodeToString(credential.getRawId()));
            body.put("userHandle", B64URL.encodeToString(credential.getResponse().getUserHandle()));
            body.put("clientDataJSON", B64URL.encodeToString(credential.getResponse().getClientDataJSON()));
            body.put("authenticatorData", B64URL.encodeToString(credential.getResponse().getAuthenticatorData()));
            body.put("signature", B64URL.encodeToString(credential.getResponse().getSignature()));
            body.put("challenge", challenge);
            return body;
        }
    }

    /** Minimal browser: keeps cookies between calls like {@code fetch(..., {credentials: 'include'})}. */
    private static final class Browser {

        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        private final Map<String, String> cookies = new LinkedHashMap<>();

        String challenge() throws Exception {
            Result result = get(passkeyUrl(CLIENT_ID, "challenge"));
            assertEquals(200, result.status(), result.body());
            return result.json().get("challenge").asText();
        }

        Result register(Device device, String accessToken, String userId) throws Exception {
            return postJson(passkeyUrl(CLIENT_ID, "save"), device.registration(challenge(), userId), accessToken, APP_ORIGIN);
        }

        Result authenticate(Map<String, String> payload) throws Exception {
            return postJson(passkeyUrl(CLIENT_ID, "authenticate"), payload, null, APP_ORIGIN);
        }

        Result get(String url) throws Exception {
            return send(request(url, APP_ORIGIN).GET());
        }

        Result preflight(String url, String origin) throws Exception {
            return send(request(url, origin)
                    .header("Access-Control-Request-Method", "POST")
                    .method("OPTIONS", HttpRequest.BodyPublishers.noBody()));
        }

        Result postJson(String url, Map<String, String> payload, String bearerToken, String origin) throws Exception {
            HttpRequest.Builder builder = request(url, origin)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(payload)));
            if (bearerToken != null) {
                builder.header("Authorization", "Bearer " + bearerToken);
            }
            return send(builder);
        }

        Result postForm(String url, Map<String, String> form) throws Exception {
            String body = form.entrySet().stream()
                    .map(entry -> enc(entry.getKey()) + "=" + enc(entry.getValue()))
                    .collect(Collectors.joining("&"));
            return send(request(url, APP_ORIGIN)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body)));
        }

        private HttpRequest.Builder request(String url, String origin) {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    .header("Origin", origin)
                    .header("Referer", origin + "/");
            if (!cookies.isEmpty()) {
                builder.header("Cookie", cookies.entrySet().stream()
                        .map(entry -> entry.getKey() + "=" + entry.getValue())
                        .collect(Collectors.joining("; ")));
            }
            return builder;
        }

        private Result send(HttpRequest.Builder builder) throws Exception {
            HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            for (String setCookie : response.headers().allValues("Set-Cookie")) {
                String[] nameValue = setCookie.split(";", 2)[0].split("=", 2);
                String value = nameValue.length > 1 ? nameValue[1] : "";
                if (value.isEmpty() || setCookie.toLowerCase().contains("max-age=0")) {
                    cookies.remove(nameValue[0].trim());
                } else {
                    cookies.put(nameValue[0].trim(), value);
                }
            }
            return new Result(response.statusCode(), response.body(), response);
        }
    }
}
