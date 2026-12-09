# Agent Instructions: Keycloak Redirectless Passkeys

This file is meant to be copied into an application project that should integrate redirectless passkey login with Keycloak. Follow it as project-local agent guidance.

Treat the passkey backend as an external API contract. Do not inspect, depend on, or reproduce backend extension internals. Integrate only the browser/client behavior described here.

## Goal

Add passkey registration and passkey login to the current application while preserving the app's existing authentication structure.

Use these endpoints:

```text
GET  {keycloakUrl}/realms/{realm}/passkey/{clientId}/health
GET  {keycloakUrl}/realms/{realm}/passkey/{clientId}/challenge
POST {keycloakUrl}/realms/{realm}/passkey/{clientId}/save
POST {keycloakUrl}/realms/{realm}/passkey/{clientId}/authenticate
```

`realm` and `clientId` must be URL-encoded in the path.

The machine-readable contract is the OpenAPI file in the extension repository: https://github.com/ls1intum/keycloak-redirectless-passkey/blob/main/docs/openapi.yaml. Error responses are usually JSON of the form `{"errorMessage": "..."}` (exceptions: `403` is `{"error": "Invalid origin"}`, and `/save` answers a missing or invalid token with plain text); successful `/save` (201) returns plain text and successful `/authenticate` (204) has no body, so decide on the HTTP status and never on the body.

## Required Configuration

Find these values in the app's config/env files. If any value is missing, ask the user before implementing:

- `keycloakUrl`: Keycloak base URL, for example `https://keycloak.example.com`.
- `realm`: Keycloak realm name.
- `clientId`: OIDC client id used by this app.
- `passkeyRpId`: WebAuthn relying party ID configured in Keycloak.

The `passkeyRpId` must match the Keycloak WebAuthn passwordless relying party ID. Use `localhost` for local development when Keycloak is configured that way.

## Before Editing

Inspect the target app and reuse existing patterns:

- Locate the existing Keycloak client setup, usually `keycloak-js`, `Keycloak`, `init`, `login`, `logout`, `token`, or `tokenParsed`.
- Locate the app's auth state module, store, context, hook, service, or provider.
- Locate the public/static directory for files served from the app root.
- Locate suitable UI entry points for authenticated users to register a passkey and unauthenticated users to sign in with a passkey.
- Reuse existing fetch/error/UI conventions, but make sure passkey calls preserve the request details listed below.

Prefer adding a small auth helper/service over placing WebAuthn logic directly inside UI components.

## Static Callback Page

Add a static file served as `/silent-check-sso.html`:

```html
<!doctype html>
<html lang="en">
  <body>
    <script>parent.postMessage(location.href, location.origin);</script>
  </body>
</html>
```

Common locations are `public/silent-check-sso.html`, `static/silent-check-sso.html`, or the framework's equivalent public directory.

## Keycloak Check SSO

Ensure the app can initialize Keycloak with:

```js
const checkSsoOptions = {
  onLoad: 'check-sso',
  pkceMethod: 'S256',
  silentCheckSsoRedirectUri: `${window.location.origin}/silent-check-sso.html`,
  silentCheckSsoFallback: false
};
```

After passkey login succeeds, run check-sso again so the app receives tokens from the newly established Keycloak browser session. `keycloak-js` throws when `init()` is called a second time on the same instance, so create a new `Keycloak` instance for this and replace the app's reference to the old one (or reload the page if the app runs check-sso on startup).

## Client Helpers

Add or reuse an endpoint builder:

```js
function passkeyUrl(path) {
  return `${keycloakUrl}/realms/${encodeURIComponent(realm)}/passkey/${encodeURIComponent(clientId)}/${path}`;
}
```

Add or reuse base64url helpers for WebAuthn `ArrayBuffer` values:

```js
function toBase64Url(buffer) {
  const bytes = new Uint8Array(buffer);
  let binary = '';
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '');
}

function fromBase64Url(value) {
  const base64 = value.replace(/-/g, '+').replace(/_/g, '/');
  const padded = base64 + '='.repeat((4 - (base64.length % 4)) % 4);
  return Uint8Array.from(atob(padded), (char) => char.charCodeAt(0));
}
```

Fetch a fresh challenge for every registration or login attempt:

```js
async function getPasskeyChallenge() {
  const res = await fetch(passkeyUrl('challenge'), { credentials: 'include' });
  const body = await res.json().catch(() => ({}));
  if (!res.ok || !body.challenge) {
    throw new Error(body.errorMessage || `Failed to get passkey challenge: ${res.status}`);
  }
  return body.challenge;
}
```

Optional availability check:

```js
async function checkPasskeyAvailability() {
  const res = await fetch(passkeyUrl('health'), { credentials: 'include' });
  const body = await res.json().catch(() => ({}));
  if (!res.ok || body.available !== true) {
    throw new Error(body.errorMessage || `Passkey API unavailable: ${res.status}`);
  }
}
```

## Register Passkey

Registration requires an authenticated Keycloak user and a bearer access token.

Use `keycloak.tokenParsed.sub` as the WebAuthn `user.id`. Do not substitute email, username, or an app-local user id.

```js
async function registerPasskey(keycloak) {
  if (!window.PublicKeyCredential) {
    throw new Error('Passkeys are not supported by this browser');
  }
  if (!keycloak?.token) {
    throw new Error('Keycloak access token is required');
  }

  const challenge = await getPasskeyChallenge();
  const userId = keycloak.tokenParsed?.sub;
  if (!userId) throw new Error('Access token subject is required');

  const username = keycloak.tokenParsed?.preferred_username || userId;
  const displayName = keycloak.tokenParsed?.name || username;
  const userIdBytes = new TextEncoder().encode(userId);
  if (userIdBytes.length > 64) {
    throw new Error('Keycloak subject is too long for WebAuthn user.id');
  }

  const credential = await navigator.credentials.create({
    publicKey: {
      challenge: fromBase64Url(challenge),
      rp: { name: document.title || 'Application', id: passkeyRpId },
      user: {
        id: userIdBytes,
        name: username,
        displayName
      },
      pubKeyCredParams: [{ type: 'public-key', alg: -7 }],
      authenticatorSelection: {
        residentKey: 'required',
        userVerification: 'required'
      },
      attestation: 'none'
    }
  });

  if (!credential) throw new Error('Passkey registration was cancelled');

  const res = await fetch(passkeyUrl('save'), {
    method: 'POST',
    credentials: 'include',
    headers: {
      'Content-Type': 'application/json',
      Authorization: `Bearer ${keycloak.token}`
    },
    body: JSON.stringify({
      deviceName: detectDeviceName(),
      credentialId: toBase64Url(credential.rawId),
      clientDataJSON: toBase64Url(credential.response.clientDataJSON),
      attestationObject: toBase64Url(credential.response.attestationObject),
      challenge
    })
  });

  if (res.status !== 201) {
    const body = await res.json().catch(() => ({}));
    throw new Error(body.errorMessage || `Passkey registration failed: ${res.status}`);
  }
}
```

Device label helper:

```js
function detectDeviceName() {
  const platform = navigator.userAgentData?.platform || navigator.platform || 'Unknown Platform';
  const browser =
    navigator.userAgentData?.brands?.find((brand) => brand.brand && brand.brand !== 'Not_A Brand')?.brand ||
    (navigator.userAgent.includes('Firefox') ? 'Firefox' :
     navigator.userAgent.includes('Edg') ? 'Edge' :
     navigator.userAgent.includes('Chrome') ? 'Chrome' :
     navigator.userAgent.includes('Safari') ? 'Safari' :
     'Unknown Browser');
  return `${platform} - ${browser}`;
}
```

`POST /save` request body:

```json
{
  "deviceName": "macOS - Chrome",
  "credentialId": "base64url(rawId)",
  "clientDataJSON": "base64url(response.clientDataJSON)",
  "attestationObject": "base64url(response.attestationObject)",
  "challenge": "challenge-from-server"
}
```

## Login With Passkey

Passkey login uses discoverable credentials. Do not set `allowCredentials`.

```js
async function loginWithPasskey() {
  if (!window.PublicKeyCredential) {
    throw new Error('Passkeys are not supported by this browser');
  }

  const challenge = await getPasskeyChallenge();

  const assertion = await navigator.credentials.get({
    publicKey: {
      challenge: fromBase64Url(challenge),
      rpId: passkeyRpId,
      userVerification: 'required'
    }
  });

  if (!assertion) throw new Error('Passkey login was cancelled');
  if (!assertion.response.userHandle) {
    throw new Error('Passkey did not return a user handle');
  }

  const res = await fetch(passkeyUrl('authenticate'), {
    method: 'POST',
    credentials: 'include',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'application/json'
    },
    body: JSON.stringify({
      credentialId: toBase64Url(assertion.rawId),
      userHandle: toBase64Url(assertion.response.userHandle),
      clientDataJSON: toBase64Url(assertion.response.clientDataJSON),
      authenticatorData: toBase64Url(assertion.response.authenticatorData),
      signature: toBase64Url(assertion.response.signature),
      challenge
    })
  });

  if (res.status !== 204) {
    const body = await res.json().catch(() => ({}));
    throw new Error(body.errorMessage || `Passkey authentication failed: ${res.status}`);
  }

  // init() works only once per Keycloak instance: use a new instance for the new session.
  const freshKeycloak = new Keycloak({ url: keycloakUrl, realm, clientId });
  const authenticated = await freshKeycloak.init(checkSsoOptions);
  if (!authenticated) {
    throw new Error('Passkey login succeeded, but no Keycloak session was found');
  }
  return freshKeycloak; // the caller must replace the app's Keycloak instance with this one
}
```

`POST /authenticate` request body:

```json
{
  "credentialId": "base64url(rawId)",
  "userHandle": "base64url(response.userHandle)",
  "clientDataJSON": "base64url(response.clientDataJSON)",
  "authenticatorData": "base64url(response.authenticatorData)",
  "signature": "base64url(response.signature)",
  "challenge": "challenge-from-server"
}
```

The authenticate call creates a Keycloak browser session and returns `204 No Content`. It does not return tokens directly. The app must run `check-sso` afterward to obtain fresh Keycloak tokens.

## Hard Requirements

- Use `credentials: 'include'` for all passkey endpoint calls.
- Send `Authorization: Bearer <token>` only to `/save`.
- Do not send a bearer token to `/authenticate`.
- Fetch a new challenge for every registration and login attempt.
- Do not retry with a used challenge after a failed request.
- A challenge is valid for 120 seconds and only for the browser that fetched it (it is tied to a Keycloak cookie). Fetch it right before calling `navigator.credentials.*`, from the same page.
- Treat every `/authenticate` status other than `204` as a failed passkey login and offer the app's normal Keycloak login (`keycloak.login()`) as fallback. This includes `200` with an HTML body, which Keycloak sends when the user has a pending required action.
- Send `credentialId`, not `rawId`, in JSON.
- Send `userHandle` during `/authenticate`.
- Do not set `allowCredentials` during passkey login.
- Set `rpId: passkeyRpId` during passkey login; without it the browser uses the page's host, which differs from a parent-domain relying party ID.
- Never call `init()` twice on the same `Keycloak` instance.
- Use `keycloak.tokenParsed.sub` as WebAuthn `user.id` during registration.
- Keep `passkeyRpId`, browser origin, Keycloak Web Origins, and Keycloak Redirect URIs aligned.
- Keep `pubKeyCredParams` compatible with the Keycloak WebAuthn policy. The default example uses ES256 (`alg: -7`).

## Validation Checklist

After implementation, verify:

- `/silent-check-sso.html` is served from the app root.
- Existing Keycloak login/logout still works.
- Keycloak check-sso initialization is configured with the silent callback page.
- Optional `GET /health` returns `available: true`.
- Registration calls `/challenge`, then `navigator.credentials.create`, then `/save`.
- Registration `/save` sends bearer auth and `credentials: 'include'`.
- Login calls `/challenge`, then `navigator.credentials.get`, then `/authenticate`.
- Login `/authenticate` sends `credentials: 'include'`, `credentialId`, and `userHandle`, with no bearer token.
- After `/authenticate` returns `204`, the app runs check-sso on a new `Keycloak` instance (or reloads) and receives tokens.
- User-facing errors are friendly for unsupported browser, cancelled prompt, failed registration, failed login, and failed post-login token refresh.

## Common Bugs To Avoid

- Missing `credentials: 'include'`, which prevents cookies from being stored or sent.
- Reusing challenges, which causes `401 Invalid or expired challenge`.
- Sending `rawId` instead of `credentialId`.
- Omitting `userHandle` during login.
- Using email, username, or an app-local id as WebAuthn `user.id`.
- Setting `allowCredentials` during login.
- Forgetting check-sso after `/authenticate` returns `204`.
- Mismatching RP ID, app origin, Keycloak Web Origins, or Keycloak Redirect URIs.
- Reading `body.error` instead of `body.errorMessage` from error responses.
- Hosting the app and Keycloak on unrelated domains: browsers that block third-party cookies then drop the Keycloak cookies this flow depends on.
