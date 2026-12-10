# Keycloak Redirectless Passkey

A Keycloak extension that lets a single-page app register passkeys and sign users in with them **without leaving the
app**. Instead of redirecting to the Keycloak login page, the app calls four small HTTP endpoints with `fetch` and then
picks up its tokens with the usual `keycloak-js` `check-sso`.

- Passkeys are stored as regular Keycloak passwordless WebAuthn credentials, so they show up in the Keycloak account
  and admin consoles.
- The login runs through Keycloak's own session handling: events, brute-force lockout checks, and SSO cookies behave as
  usual.

## Get started

You need two things: the extension installed in Keycloak, and a few lines of JavaScript in your app.

| Step | Who | Guide |
|---|---|---|
| 1. Install the JAR and configure realm and client | Keycloak admin | [docs/forKeycloakAdmins.md](docs/forKeycloakAdmins.md) |
| 2. Add passkey registration and login to the app | App developer | [docs/forApplicationDevs.md](docs/forApplicationDevs.md) |
| 2 (alternative). Let an AI coding agent do step 2 | App developer | copy [docs/forAGENTS.md](docs/forAGENTS.md) into your app's repository |

UI recommendations (buttons, prompts, deletion dialog) are in [docs/passkey-design-guide.pdf](docs/passkey-design-guide.pdf).

### Admin quick summary

- Use Keycloak `26.8` or newer.
- Download `keycloak-redirectless-passkey-<version>.jar` from the
  [releases](https://github.com/ls1intum/keycloak-redirectless-passkey/releases) (or from Maven Central:
  `de.tum.cit.aet:keycloak-redirectless-passkey`), copy it to Keycloak's `providers/`
  directory (in Docker: mount it to `/opt/keycloak/providers`), and restart Keycloak.
- In the realm, open `Authentication` -> `Policies` -> `WebAuthn Passwordless Policy`: enable passkeys, set the Relying
  Party ID, require discoverable credentials, and set user verification to `Required`.
- For each app client, set `Web Origins` and `Redirect URIs`, including the silent check-sso page.
- Check the result: `GET /realms/{realm}/passkey/{clientId}/health` answers `"available": true`.

### Developer quick summary

- Serve a silent check-sso page (for example `/silent-check-sso.html`) and initialize `keycloak-js` with
  `onLoad: 'check-sso'`.
- Always send cookies: `fetch(url, { credentials: 'include' })`.
- **Register** (user logged in): `GET /challenge` -> `navigator.credentials.create()` with the Keycloak user id
  (`tokenParsed.sub`) as `user.id` -> `POST /save` with `Authorization: Bearer <token>`. Success is `201`.
- **Login** (user logged out): `GET /challenge` -> `navigator.credentials.get()` -> `POST /authenticate` with
  `credentialId` and `userHandle`. Success is `204`; then run `check-sso` again, on a new `Keycloak` instance, to
  receive tokens.

## API at a glance

All endpoints live under `/realms/{realm}/passkey/{clientId}`:

| Endpoint | Purpose | Success |
|---|---|---|
| `GET /health` | Is the extension installed and the client usable? | `200` |
| `GET /challenge` | Single-use challenge, valid for 120 seconds | `200` |
| `POST /save` | Store a passkey for the user of the bearer token | `201` |
| `POST /authenticate` | Verify a passkey and start a Keycloak browser session | `204` |

Errors are usually JSON of the form `{"errorMessage": "..."}`. Exceptions and full details: [API reference](docs/forApplicationDevs.md#api-reference)
and [docs/openapi.yaml](docs/openapi.yaml).

## How it works

The extension is a Keycloak `RealmResourceProvider`.

1. `/challenge` stores a random challenge in a Keycloak authentication session, identified by a cookie.
2. `/save` checks the bearer token, the challenge, and the WebAuthn registration, then stores the passkey through
   Keycloak's credential provider.
3. `/authenticate` checks the challenge and the WebAuthn assertion, runs Keycloak's regular post-login steps, and
   answers `204 No Content` with the Keycloak login cookies. It returns no tokens.
4. The app runs `check-sso` again (`init({ onLoad: 'check-sso' })` on a new `Keycloak` instance). Keycloak sees the new session cookie and silently hands out
   tokens.

```mermaid
sequenceDiagram
    participant User
    participant Browser
    participant App as SPA (React/Vue)
    participant Plugin as Keycloak Extension
    participant KC as Keycloak Core

    User->>App: Click "Sign in with Passkey"
    App->>Plugin: GET /challenge
    Plugin-->>App: 200 { challenge: "..." }
    App->>Browser: navigator.credentials.get()
    Browser-->>User: Show TouchID/FaceID
    User->>Browser: Touch/Scan
    Browser-->>App: Assertion (Signature)
    App->>Plugin: POST /authenticate { signature, ... }
    Plugin->>KC: Verify & Start Session
    KC-->>App: 204 No Content (Set-Cookie: KEYCLOAK_IDENTITY)
    Note over App: Session established, but no tokens yet!
    App->>KC: keycloak.init({ onLoad: 'check-sso' })
    KC-->>App: Fresh Access Token
    App-->>User: Logged in successfully!
```

## Compatibility

| Extension | Built against | Runs on |
|---|---|---|
| `1.4.0` | Keycloak 26.6.3 | Keycloak 26.6.3 and newer |
| `1.5.0` | Keycloak 26.8.2 | Keycloak 26.8.0 and newer (tested with 26.8.0 and 26.8.2) |
| `1.6.0` | Keycloak 26.8.2 | Keycloak 26.8.0 and newer (tested with 26.8.0 and 26.8.2) |

Up to `1.5.0` the JAR is Java 17 bytecode; from `1.6.0` it needs Java 21, which the official Keycloak image has shipped since before 26.8.

The extension uses internal Keycloak APIs that change between Keycloak releases, and a mismatch only shows up at
runtime (`NoSuchMethodError` in the server log). Check this table before upgrading Keycloak or the extension.

## Limitations

- The extension registers passkeys and logs in with them. Listing and deleting passkeys is done in the Keycloak account
  console.
- App and Keycloak should share a registrable domain (for example `app.example.com` and `auth.example.com`). On
  unrelated domains, browsers that block third-party cookies drop the cookies this flow needs.
- If Keycloak needs the user to do something first (a pending required action such as "update password"),
  `/authenticate` answers `200` with a Keycloak HTML page instead of `204`, and the user is not logged in. Apps should
  then fall back to the normal Keycloak login.

## Development

Requires JDK 21 or newer and Maven (the JAR targets Java 21, which is what the official Keycloak image runs on); the tests additionally need Docker.

```bash
mvn -B clean package            # build target/keycloak-redirectless-passkey-<version>.jar
mvn -B clean verify -Dgpg.skip  # build, then run the end-to-end tests against a Keycloak container
```

The end-to-end test (`src/test/java/.../PasskeyFlowIT.java`) starts a real Keycloak with the built JAR and registers
and uses a passkey through a software authenticator. To test another Keycloak version, add
`-Dit.keycloak.version=26.8.0`. The Keycloak server log of the last run is written to `target/keycloak-it.log`.

Contributor and AI-agent notes are in [AGENTS.md](AGENTS.md).

## License

[MIT](LICENSE)
