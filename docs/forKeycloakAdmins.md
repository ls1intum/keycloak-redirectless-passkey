# Keycloak Admin Setup

To make the passkey extension work, Keycloak admins need to install the provider JAR and configure the target realm and clients.

Minimum supported Keycloak version: `26.8` (see the [compatibility table](../README.md#compatibility)).

## 1. Install The Provider

1. Download `keycloak-redirectless-passkey-<version>.jar` from the [GitHub releases](https://github.com/ls1intum/keycloak-redirectless-passkey/releases), or build it with `mvn -B clean package` (the JAR is written to `target/`). You only need the main JAR, not the `-sources` or `-javadoc` one.
2. Copy it into Keycloak's providers directory:

```bash
cp keycloak-redirectless-passkey-*.jar keycloak/providers/
```

3. If Keycloak runs in Docker, mount the providers directory into the container:

```yaml
services:
  keycloak:
    volumes:
      - ./keycloak/providers:/opt/keycloak/providers:ro
```

4. Restart Keycloak so the provider is loaded.

To check that the provider is loaded, open this URL in a browser (replace the placeholders). It must answer with `"available": true`:

```text
https://<keycloak-host>/realms/<realm>/passkey/<clientId>/health
```

## 2. Configure Passwordless WebAuthn

In the target realm open the Passkey settings: `Authentication` -> `Policies` -> `WebAuthn Passwordless Policy` and configure the following settings:

1. `Enable Passkeys` -> `ON`.
2. Set the Passwordless Relying Party ID to the largest common application host. So if the apps are running at `app1.foo.example.com` and `app2.foo.example.com`, that would be `foo.example.com`. Use `localhost` for local development.
3. Set `Require discoverable credential` to `Yes`.
4. Set `User verification requirement` to `Required`.

## 3. Configure Each Client

For every OIDC client that should use passkey login:

1. Add the application origin to `Web Origins`, for example `https://app.example.com`. `+` (allow the origins of all redirect URIs) and `*` also work. Requests from any other origin are answered with `403`.
2. Add the application callback URLs to `Redirect URIs`.
3. Add the silent check-sso page to `Redirect URIs`, for example `https://app.example.com/silent-check-sso.html`.

After this setup, the extension is available under:

```text
/realms/{realm}/passkey/{clientId}/challenge
/realms/{realm}/passkey/{clientId}/save
/realms/{realm}/passkey/{clientId}/authenticate
/realms/{realm}/passkey/{clientId}/health
```

## 4. Optional Settings And Operations

- **Several applications, one passkey:** a passkey works for every application whose host is the relying party ID or a subdomain of it. Each application still needs its own client with `Web Origins` and `Redirect URIs`.
- **Same site recommended:** host Keycloak and the applications under the same registrable domain (for example `auth.example.com` and `app.example.com`). The login relies on Keycloak cookies, and browsers that block third-party cookies drop them when the two are on unrelated domains.
- **Viewing and deleting passkeys:** the extension only registers passkeys and logs in with them. Users manage them in the Keycloak account console under `Account security` -> `Signing in`; admins under `Users` -> user -> `Credentials`. Passkeys are stored as regular `Passkey`/passwordless WebAuthn credentials.
- **Auditing:** registrations and failed logins are written as Keycloak events with the detail `auth_method=passkey` and a `reason`. Enable `Realm settings` -> `Events` -> `Save events` to see them in the admin console; failures also appear as warnings in the server log.

## Troubleshooting

| Symptom | Likely cause |
|---|---|
| `404` on `/realms/{realm}/passkey/...` | JAR not in `providers/`, or Keycloak not restarted. |
| `500` with `NoSuchMethodError` in the server log | Keycloak version and extension version do not match (see the compatibility table). |
| `400` "Unable to resolve OIDC client..." | Wrong `clientId` in the URL, client disabled, or not an OpenID Connect client. |
| `403` "Invalid origin" | The application origin is missing in the client's `Web Origins`. |
| `400` "...validation failed" on save, or `401` "Invalid passkey" on login | Relying party ID does not match the application host, or user verification is `Required` but the device did not perform it. |
| Login returns `204` but the application gets no tokens | The silent check-sso page is missing in `Redirect URIs`, or the browser blocks third-party cookies. |
