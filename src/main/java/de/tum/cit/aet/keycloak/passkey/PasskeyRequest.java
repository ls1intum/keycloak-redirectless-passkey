package de.tum.cit.aet.keycloak.passkey;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
public class PasskeyRequest {

    private String credentialId;

    private String userHandle;

    private String deviceName;

    private String attestationObject;

    private String clientDataJSON;

    private String authenticatorData;

    private String signature;

    private String challenge;
}
