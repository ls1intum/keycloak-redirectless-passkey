# Application Developer Setup

This guide covers only what must be configured in the client application. It assumes a Keycloak admin has already installed the provider and configured the realm/client.

The snippets use plain JavaScript and [`keycloak-js`](https://www.npmjs.com/package/keycloak-js), so they work with any framework. If you let an AI coding agent do the integration, give it [forAGENTS.md](forAGENTS.md) instead. The exact HTTP contract is in [openapi.yaml](openapi.yaml).

The flow in one picture:

```text
Register (user is logged in):   GET /challenge -> navigator.credentials.create() -> POST /save          (201)
Login (user is logged out):     GET /challenge -> navigator.credentials.get()    -> POST /authenticate  (204)
                                -> check-sso with a new Keycloak instance to receive tokens
```

## 1. Client Configuration

Configure your app with the Keycloak base URL, realm, client id, and the WebAuthn RP ID from your Keycloak admin:

```js
const keycloakConfig = {
  url: 'https://keycloak.example.com',
  realm: 'my-realm',
  clientId: 'my-client'
};

const passkeyRpId = 'example.com';
```

The `passkeyRpId` must match the Passwordless WebAuthn relying party ID configured in Keycloak.

## 2. Silent Check SSO

Add a silent check-sso callback page to your app, for example `public/silent-check-sso.html`:

```html
<!doctype html>
<html lang="en">
  <body>
    <script>parent.postMessage(location.href, location.origin);</script>
  </body>
</html>
```

Initialize `keycloak-js` with `check-sso` when your app starts:

```js
import Keycloak from 'keycloak-js';

const checkSsoOptions = {
  onLoad: 'check-sso',
  pkceMethod: 'S256',
  silentCheckSsoRedirectUri: `${window.location.origin}/silent-check-sso.html`,
  silentCheckSsoFallback: false
};

let keycloak = new Keycloak(keycloakConfig);
await keycloak.init(checkSsoOptions); // resolves to true if the user is already logged in
```

## 3. Passkey Endpoints

Build endpoint URLs with the client id in the path:

```js
function passkeyUrl(path) {
  return `${keycloakConfig.url}/realms/${encodeURIComponent(keycloakConfig.realm)}/passkey/${encodeURIComponent(keycloakConfig.clientId)}/${path}`;
}
```

Always fetch a fresh challenge before registering or authenticating:

```js
async function checkPasskeyExtensionHealth() {
  const res = await fetch(passkeyUrl('health'), { credentials: 'include' });
  const body = await res.json().catch(() => ({}));
  if (!res.ok || body.available !== true) {
    throw new Error(body.errorMessage || 'Passkey extension is not available');
  }
}

async function getChallenge() {
  const res = await fetch(passkeyUrl('challenge'), { credentials: 'include' });
  const body = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(body.errorMessage || 'Failed to get challenge');
  return body.challenge;
}
```

## 4. Encoding

WebAuthn returns binary `ArrayBuffer` values. Encode them as base64url before sending JSON:

```js
function toBase64Url(buffer) {
  const bytes = new Uint8Array(buffer);
  let binary = '';
  for (const b of bytes) binary += String.fromCharCode(b);
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '');
}

function fromBase64Url(value) {
  const base64 = value.replace(/-/g, '+').replace(/_/g, '/');
  const padded = base64 + '='.repeat((4 - (base64.length % 4)) % 4);
  return Uint8Array.from(atob(padded), (c) => c.charCodeAt(0));
}
```

## 5. Register A Passkey

Registration requires a logged-in user and a bearer token. Use the Keycloak subject (`sub`) as the WebAuthn user id:

```js
async function registerPasskey() {
  const challenge = await getChallenge();
  const userId = keycloak.tokenParsed?.sub;
  if (!userId) throw new Error('Access token subject is required');

  const username = keycloak.tokenParsed?.preferred_username || userId;
  const displayName = keycloak.tokenParsed?.name || username;
  const userIdBytes = new TextEncoder().encode(userId);
  if (userIdBytes.length > 64) {
    throw new Error('User id is too long for WebAuthn user.id');
  }

  const credential = await navigator.credentials.create({
    publicKey: {
      challenge: fromBase64Url(challenge),
      rp: { name: 'My App', id: passkeyRpId },
      user: {
        id: userIdBytes,
        name: username,
        displayName
      },
      pubKeyCredParams: [{ type: 'public-key', alg: -7 }],
      authenticatorSelection: { residentKey: 'required', userVerification: 'required' },
      attestation: 'none'
    }
  });

  const platform =
    navigator.userAgentData?.platform ||
    navigator.platform ||
    'Unknown Platform';

  const browser =
    navigator.userAgentData?.brands?.find((b) => b.brand && b.brand !== 'Not_A Brand')?.brand ||
    (navigator.userAgent.includes('Firefox') ? 'Firefox' :
     navigator.userAgent.includes('Edg') ? 'Edge' :
     navigator.userAgent.includes('Chrome') ? 'Chrome' :
     navigator.userAgent.includes('Safari') ? 'Safari' :
     'Unknown Browser');

  const deviceName = `${platform} - ${browser}`;

  const res = await fetch(passkeyUrl('save'), {
    method: 'POST',
    credentials: 'include',
    headers: {
      'Content-Type': 'application/json',
      Authorization: `Bearer ${keycloak.token}`
    },
    body: JSON.stringify({
      deviceName,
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

The example uses `alg: -7` (`ES256`). Keep `pubKeyCredParams` aligned with the algorithms allowed in the Keycloak Passwordless WebAuthn policy.

## 6. Login With A Passkey

Passkey login uses a discoverable credential, so do not set `allowCredentials`:

```js
async function loginWithPasskey() {
  const challenge = await getChallenge();
  const assertion = await navigator.credentials.get({
    publicKey: {
      challenge: fromBase64Url(challenge),
      rpId: passkeyRpId,
      userVerification: 'required'
    }
  });

  if (!assertion.response.userHandle) {
    throw new Error('Passkey did not return a user handle');
  }

  const res = await fetch(passkeyUrl('authenticate'), {
    method: 'POST',
    credentials: 'include',
    headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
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
    throw new Error(body.errorMessage || `Passkey auth failed: ${res.status}`);
  }

  // A Keycloak instance can only be initialized once, so pick up the new session with a new instance.
  keycloak = new Keycloak(keycloakConfig);
  const authenticated = await keycloak.init(checkSsoOptions);
  if (!authenticated) {
    throw new Error('Passkey login succeeded, but no Keycloak session was found');
  }
  // keycloak.token and keycloak.tokenParsed are set now
}
```

If the passkey login fails for any reason, offer the normal Keycloak login (`keycloak.login()`) as a fallback.

`/authenticate` only creates the Keycloak browser session. The `check-sso` at the end turns it into tokens. `keycloak-js` allows `init()` only once per instance, which is why the example creates a new `Keycloak` instance; if your app already runs `check-sso` on startup, reloading the page (`window.location.reload()`) works as well. Set `rpId` to the same relying party ID that was used for registration, otherwise the browser will not offer the passkey.

## API Reference

All paths are relative to `{keycloakUrl}/realms/{realm}/passkey/{clientId}`. The machine-readable version is [openapi.yaml](openapi.yaml).

| Endpoint | Success | Errors |
|---|---|---|
| `GET /health` | `200` `{"status":"UP","available":true,"extension":"passkey"}` | `400` unknown client |
| `GET /challenge` | `200` `{"challenge":"<base64url>"}` | `400` unknown client |
| `POST /save` | `201` (plain text) | `400` invalid payload, `401` missing/invalid bearer token, token of another client, or invalid/expired challenge |
| `POST /authenticate` | `204` (no body, sets the Keycloak login cookies) | `400` missing field or invalid payload, `401` invalid/expired challenge or "Invalid passkey" (also for unknown, disabled or locked-out users and unknown credentials) |

Things to know:

- Errors are JSON of the form `{"errorMessage": "..."}`, with two exceptions: `/save` answers a missing or invalid bearer token with plain text, and `403` has the form `{"error": "Invalid origin"}`. Every endpoint can return `403` (the page's origin is not in the client's Web Origins) and `500` (server misconfiguration, see the Keycloak log). Read error bodies defensively, as the examples do.
- Decide on the status code. Any `/authenticate` response other than `204` means the user is not logged in. In particular, if Keycloak needs the user to do something first (a pending required action such as "update password"), the answer is `200` with a Keycloak HTML page; send the user through the normal login (`keycloak.login()`) in that case.
- A challenge can be used once, expires after 120 seconds, and only works in the browser that requested it, because it is tied to a Keycloak cookie. Request it right before `navigator.credentials.create()`/`get()`.
- The browser sends the `Origin` header automatically; it must be listed in the client's Web Origins.
- `/authenticate` returns no tokens. It creates the Keycloak browser session; `check-sso` turns that session into tokens.
- The extension has no endpoints to list or delete passkeys. Link users to the Keycloak account console (`{keycloakUrl}/realms/{realm}/account`) for that.
- The flow depends on Keycloak cookies. If your app and Keycloak are on unrelated domains, browsers that block third-party cookies will break it; host them under the same registrable domain (for example `app.example.com` and `auth.example.com`).

## Important Client Rules

- Use `credentials: 'include'` for all passkey endpoint calls.
- Send `Authorization: Bearer <token>` only for `/save`.
- Use `credentialId`, not `rawId`, in the JSON payload.
- Send `userHandle` during `/authenticate`.
- Keep the RP ID, app origin, and Keycloak client configuration aligned.
