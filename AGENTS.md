# AGENTS.md

Guidance for AI coding agents (and human contributors) working on this repository. To integrate the extension into an application instead, use `docs/forAGENTS.md`.

## What this is

A Keycloak extension (a single `RealmResourceProvider` JAR) that lets a SPA do passkey registration and login over plain `fetch` calls, with no redirect to the Keycloak login page. It is mounted at `/realms/{realm}/passkey/{clientId}/{health|challenge|save|authenticate}`. `README.md` has the end-to-end flow and sequence diagram; `docs/forKeycloakAdmins.md` and `docs/forApplicationDevs.md` cover the two audiences; `docs/openapi.yaml` is the HTTP contract.

## Build and test

Maven, Java 21 target (`<release>21</release>`, the Java version of the official Keycloak 26.8 image; CI builds with JDK 25), Lombok via annotation processor. No linter is configured.

```bash
mvn -B clean package                                        # build target/keycloak-redirectless-passkey-<version>.jar
mvn -B clean verify -Dgpg.skip                              # build + end-to-end tests (needs Docker)
mvn -B clean verify -Dgpg.skip -Dit.test='PasskeyFlowIT#saveRequiresBearerToken'   # a single test
mvn -B clean verify -Dgpg.skip -Dit.keycloak.version=26.8.0 # run the tests against another Keycloak version
```

- Always pass `-Dgpg.skip` to `verify`/`install` locally: `maven-gpg-plugin` signs at the `verify` phase and needs a GPG key. `maven-javadoc-plugin` runs on `package`, so Javadoc errors break the build.
- `src/test/java/de/tum/cit/aet/keycloak/passkey/PasskeyFlowIT.java` is the only test. It runs in the `integration-test` phase (failsafe, so the class name must end in `IT`), starts `quay.io/keycloak/keycloak:<it.keycloak.version>` with the freshly built JAR and `src/test/resources/test-realm.json`, and drives the endpoints with the `webauthn4j-test` software authenticator. The server log of the last run is in `target/keycloak-it.log`; read it when a test gets an unexpected status.
- All Keycloak and Lombok dependencies are `provided` scope. `webauthn4j` is not declared for main code; it comes transitively from `keycloak-services`. Keep the `webauthn4j.version` property (used for `webauthn4j-test`) equal to that transitive version. Renovate is told to leave it alone in `renovate.json` for that reason. The JAR bundles no dependencies.
- Keycloak version is the `keycloak.version` property in `pom.xml` (currently 26.8.2). The minimum supported runtime is 26.8.0. The extension uses Keycloak-internal APIs (`keycloak-services`, `keycloak-server-spi-private`) and `webauthn4j` classes that change between minor versions and fail only at runtime with `NoSuchMethodError`, so after any Keycloak bump or API change rerun the tests with `-Dit.keycloak.version=26.8.0` and update the compatibility table in `README.md`. The build should stay free of deprecation warnings (`-Dmaven.compiler.showDeprecation=true`); if a replacement API is missing in the minimum version, raise the minimum rather than keep the deprecated call. The one exception is the `ServerProperty` constructor in `PasskeyWebAuthnService.buildServerProperty` (suppressed there): with `ServerProperty.builder()` registration still works but every login fails with `BadOriginException`, which `PasskeyFlowIT` catches.
- CI: `.github/workflows/build.yml` runs `verify` on pushes and pull requests, once per Keycloak version in its matrix (the minimum and the build version; keep both in line with `pom.xml` and the README table). Publishing a GitHub release triggers `.github/workflows/release-build.yml`, which runs the same build and tests and attaches the JARs. Bump `<version>` in `pom.xml` (and `info.version` in `docs/openapi.yaml`) first. Maven Central is a separate, manual step: `.github/workflows/publish-maven-central.yml` is started by hand with a release tag, signs the artifacts and uploads them to the Central Portal, where the deployment must then be published by hand (`autoPublish` is `false`). It uses the organization secrets `GPG_KEY`, `GPG_PASSPHRASE`, `OSSRH_USERNAME` and `OSSRH_TOKEN`.

## Architecture

Everything lives in `src/main/java/de/tum/cit/aet/keycloak/passkey/`. Registration is via `META-INF/services/org.keycloak.services.resource.RealmResourceProviderFactory` (provider ID `passkey`). `META-INF/beans.xml` enables CDI bean discovery, and `UserPasskeyResource` keeps a no-arg constructor for CDI; the session-taking constructor is the one used at runtime.

`UserPasskeyProviderFactory` → `UserPasskeyProvider` → `UserPasskeyResource` (JAX-RS, `@Path("/")`). The resource is the orchestrator and creates three package-private helpers per request, each wrapping the `KeycloakSession`:

- **`PasskeyChallengeService`**: challenges are stored as auth notes (`passkey.challenge` and `passkey.challenge.issuedAt`) on a Keycloak `AuthenticationSession` for the client, with a 120s TTL. The session is found through the browser's root auth-session cookie, so `/challenge` and `/save` or `/authenticate` must be called by the same browser with `credentials: 'include'`. Challenges are single-use: `consumeChallenge` removes a challenge as soon as it matches, also when it turns out to be expired or the WebAuthn verification fails afterwards. Requests rejected before that point (missing body or fields, bad token) leave it in place.
- **`PasskeyWebAuthnService`**: WebAuthn verification through `webauthn4j` and Keycloak's own `WebAuthnCredentialProvider`. Passkeys are stored as standard Keycloak `webauthn-passwordless` credentials, with no custom storage. The user is resolved from the WebAuthn `userHandle`, which is the base64url of the Keycloak user ID, so the client must register with `user.id = tokenParsed.sub`. The `ServerProperty` takes its RP ID from the realm's WebAuthn passwordless policy. The accepted origin is the request's `Origin` header, which is required and must match the client's Web Origins (`*`, `+` or an explicit origin), plus the policy's extra origins. A missing `Origin` header fails with 400; a disallowed one ends as 403 (see response shapes below).
- **`PasskeyBrowserLoginService`**: after a successful assertion, `/authenticate` builds a synthetic OIDC `AuthenticationSession` (response_type=`none`, a redirect URI validated with `RedirectUtils` from the Referer, then Origin, then the client base URL, then configured redirect URIs) and calls `AuthenticationManager.nextActionAfterAuthentication`. This runs the normal Keycloak post-auth pipeline, including required actions, events and session creation. The resource then discards the redirect, keeps only its `Set-Cookie` headers, and returns `204 No Content`. No tokens are returned; the SPA runs `keycloak-js` `check-sso` afterwards to pick up the new session cookie.

`PasskeyRequest` is the single Lombok DTO for both `/save` and `/authenticate` bodies. Field names (`credentialId`, `userHandle`, `clientDataJSON`, ...) are part of the public API contract documented in `docs/`.

### Cross-cutting behaviors to preserve

- **Client resolution**: every endpoint resolves `{clientId}` from the path via `realm.getClientByClientId`, requiring an enabled OIDC client, and puts it on the session context. CORS (`applyCors`) depends on this: it uses Keycloak's `Cors` with the client's Web Origins. All responses, including errors, go through `withCors`.
- **`/save`** authenticates via `AppAuthManager.BearerTokenAuthenticator` and requires the bearer token's client to match the path `clientId`. `/authenticate` takes no bearer token.
- **`/authenticate` pre-checks** run before the signature is verified: user enabled, brute-force lockout, and credential bound to user. A failed signature check (webauthn4j `VerificationException`) is mapped to 401. Every rejected login (unknown user, unknown credential, disabled or locked-out user, failed verification) gets the same 401 "Invalid passkey" via `invalidPasskeyResponse()`, with the specific reason only in the event log; never add a distinguishable response. Failed passkey logins are deliberately not reported to `BruteForceProtector`: Keycloak ignores WebAuthn categories there itself, and counting would let anyone who knows a user ID lock that user out. The lockout *check* stays.
- **Response shapes**: errors are Keycloak `ErrorResponse` JSON, `{"errorMessage": "..."}`; `/save` answers 201 and its missing-token 401 as plain text. Keycloak's `Cors` helper turns any response for an origin outside the client's Web Origins into 403.
- **Events**: failures are emitted as Keycloak `REGISTER` or `LOGIN_ERROR` events with `auth_method=passkey` and `passkey_operation` and `reason` details. Only a 10-character credential-ID prefix is logged.

## Docs to keep in sync

The HTTP contract is described in four places: `docs/openapi.yaml` (authoritative), the API reference in `docs/forApplicationDevs.md`, `docs/forAGENTS.md`, and the summary tables in `README.md`. Update all of them, and the assertions in `PasskeyFlowIT`, whenever request/response shapes, status codes or required headers change. `docs/forAGENTS.md` is not about this repository: it is meant to be copied into *consumer* apps and treats the backend as a black-box API, so it must stay self-contained. `llms.txt` is the index of all docs for LLM tools; add new doc files there.
