/**
 * $Id$
 */
package com.untangle.uvm;

import java.io.Serializable;
import java.util.LinkedList;

import org.apache.commons.lang3.StringUtils;
import org.json.JSONObject;
import org.json.JSONString;

import com.untangle.uvm.util.SafeCheck;
import com.untangle.uvm.util.SafeType;

/**
 * Uvm administrator settings.
 */
@SuppressWarnings("serial")
public class AdminSettings implements Serializable, JSONString
{
    /**
     * Credential source for the Captive Portal Google OAuth integration.
     * DEFAULT keeps the existing Arista-managed path; CUSTOM uses the
     * customer-supplied client ID and secret stored on this appliance.
     */
    public enum OAuthCredentialMode { DEFAULT, CUSTOM }

    private LinkedList<AdminUserSettings> users = new LinkedList<>();
    private Long version = null;
    private String defaultUsername = "admin";

    /**
     * Captive Portal Google OAuth credential source selection. Never null on disk;
     * defaults to DEFAULT so upgraded appliances continue the managed path.
     */
    private OAuthCredentialMode cpOAuthCredentialMode = OAuthCredentialMode.DEFAULT;

    /**
     * Public OAuth 2.0 client identifier. Visible to authorized administrators.
     */
    private String cpOAuthClientId = null;

    /**
     * Transient plaintext client secret, only present on inbound setSettings calls.
     * Marked OPAQUE_SECRET so logs/diagnostics do not expose it.
     */
    @SafeCheck(SafeType.OPAQUE_SECRET)
    private String cpOAuthClientSecret = null;

    /**
     * Encrypted (PasswordUtil) client secret persisted to disk and returned by
     * settings RPCs. The UI displays the separately calculated redacted preview.
     */
    private String cpOAuthEncryptedClientSecret = null;

    private transient String cpOAuthClientSecretRedacted = null;

    public AdminSettings() { }

    /**
     * Create a response copy without plaintext and with a computed secret preview.
     * Administrator users retain the existing shared-reference behavior.
     *
     * @return a settings response with a redacted preview of the stored secret
     */
    public AdminSettings copyForReadback()
    {
        AdminSettings response = new AdminSettings();
        response.setUsers(getUsers());
        response.setVersion(getVersion());
        response.setDefaultUsername(getDefaultUsername());
        response.setCpOAuthCredentialMode(getCpOAuthCredentialMode());
        response.setCpOAuthClientId(getCpOAuthClientId());
        response.setCpOAuthEncryptedClientSecret(getCpOAuthEncryptedClientSecret());

        String encryptedSecret = getCpOAuthEncryptedClientSecret();
        if (StringUtils.isNotBlank(encryptedSecret)) {
            String decryptedSecret = PasswordUtil.getDecryptPassword(encryptedSecret);
            if (StringUtils.isNotBlank(decryptedSecret)) {
                response.setCpOAuthClientSecretRedacted(decryptedSecret.length() <= 4
                    ? "***" : "***" + decryptedSecret.substring(decryptedSecret.length() - 4));
            }
        }

        return response;
    }

    public LinkedList<AdminUserSettings> getUsers() { return users; }
    public void setUsers( LinkedList<AdminUserSettings> users ) { this.users = users; }

    public Long getVersion() { return version; }
    public void setVersion( Long newValue ) { this.version = newValue; }

    public String getDefaultUsername() { return defaultUsername; }
    public void setDefaultUsername( String newValue ) { this.defaultUsername = newValue; }

    public OAuthCredentialMode getCpOAuthCredentialMode() { return cpOAuthCredentialMode; }
    public void setCpOAuthCredentialMode(OAuthCredentialMode mode ) {
        this.cpOAuthCredentialMode = ( mode == null ) ? OAuthCredentialMode.DEFAULT : mode;
    }

    public String getCpOAuthClientId() { return cpOAuthClientId; }
    public void setCpOAuthClientId(String clientId ) { this.cpOAuthClientId = clientId; }

    public String getCpOAuthClientSecret() { return null; }
    public void setCpOAuthClientSecret(String clientSecret ) { this.cpOAuthClientSecret = clientSecret; }
    public String transientGetCaptivePortalOAuthClientSecret() { return cpOAuthClientSecret; }

    public String getCpOAuthEncryptedClientSecret() { return cpOAuthEncryptedClientSecret; }
    public void setCpOAuthEncryptedClientSecret(String encryptedClientSecret ) { this.cpOAuthEncryptedClientSecret = encryptedClientSecret; }

    public String getCpOAuthClientSecretRedacted() { return cpOAuthClientSecretRedacted; }
    public void setCpOAuthClientSecretRedacted(String redactedSecret ) { this.cpOAuthClientSecretRedacted = redactedSecret; }

    public void addUser(AdminUserSettings user)
    {
        this.users.add(user);
    }

    public String toJSONString()
    {
        JSONObject jO = new JSONObject(this);
        jO.remove("cpOAuthClientSecret");
        jO.remove("cpOAuthEncryptedClientSecret");
        return jO.toString();
    }
}
