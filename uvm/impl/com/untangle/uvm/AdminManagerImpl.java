/**
 * $Id$
 */
package com.untangle.uvm;

import com.untangle.uvm.event.AdminLoginEvent;
import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.util.Arrays;
import java.util.List;
import java.util.HashMap;
import java.util.Map;

/**
 * Remote interface for administrative user management.
 */
public class AdminManagerImpl implements AdminManager
{
    private static final String INITIAL_USER_DESCRIPTION = "System Administrator";
    private static final String INITIAL_USER_LOGIN = "admin";
    private static final String INITIAL_USER_PASSWORD = "passwd";

    private static final String KERNEL_VERSION_SCRIPT = "/bin/uname -r";
    private static final String REBOOT_COUNT_SCRIPT = System.getProperty("uvm.bin.dir") + "/ut-reboot-count.sh";

    /**
     * Current AdminSettings schema version. Increment when adding fields that
     * need a defined on-disk starting state on upgrade.
     */
    private static final long SETTINGS_VERSION = 4L;

    /**
     * Current export envelope version. Bump when the envelope's fields change.
     */
    private static final int OAUTH_EXPORT_ENVELOPE_VERSION = 1;

    
    private final Logger logger = LogManager.getLogger(this.getClass());

    private AdminSettings settings;

    /**
     * Setup admin manager.
     *
     */
    protected AdminManagerImpl()
    {
        SettingsManager settingsManager = UvmContextFactory.context().settingsManager();
        AdminSettings readSettings = null;
        String settingsFileName = System.getProperty("uvm.settings.dir") + "/untangle-vm/" + "admin.js";

        try {
            readSettings = settingsManager.load( AdminSettings.class, settingsFileName );
        } catch (SettingsManager.SettingsException e) {
            logger.warn("Failed to load settings:",e);
        }

        /**
         * If there are still no settings, just initialize
         */
        if (readSettings == null) {
            logger.warn("No settings found - Initializing new settings.");

            AdminSettings newSettings = new AdminSettings();
            newSettings.setVersion(SETTINGS_VERSION); /* v3 as of v16.0; v4 adds Captive Portal OAuth fields */
            newSettings.addUser(new AdminUserSettings(INITIAL_USER_LOGIN, INITIAL_USER_PASSWORD, INITIAL_USER_DESCRIPTION, ""));

            // pass the settings to the OEM override function and use the override settings
            AdminSettings overrideSettings = (AdminSettings)UvmContextFactory.context().oemManager().applyOemOverrides(newSettings);
            this.setSettings(overrideSettings, true);
        }
        else {
            logger.debug("Loading Settings...");

            this.settings = readSettings;

            if (this.settings.getVersion() == null || this.settings.getVersion() == 2) {
                /*
                 * If we just loaded version 2 settings, doing a setSettings will blank the passwordHashBase64
                 * field for any user that already has passwordHashShadow defined (which should just be the
                 * 'admin' user.
                 */
                this.settings.setVersion(3L);
                this.setSettings(this.settings, true);
            }

            if (this.settings.getVersion() == 3) {
                /*
                 * v3 -> v4: introduces Captive Portal Google OAuth credentials. Ensure the mode is explicitly DEFAULT on disk so upgraded
                 * customers stay on the default path.
                 */
                this.settings.setCpOAuthCredentialMode(AdminSettings.OAuthCredentialMode.DEFAULT);
                this.settings.setCpOAuthClientSecret(null);
                this.settings.setVersion(SETTINGS_VERSION);
                this.setSettings(this.settings, false);
            }

            if (logger.isDebugEnabled())
                logger.debug("Settings: {}", this.settings.toJSONString());
        }

        /**
         * If the settings file date is newer than the system files, re-sync them
         */
        if ( ! UvmContextFactory.context().isDevel() ) {
            File settingsFile = new File( settingsFileName );
            File shadowFile = new File("/etc/shadow");
            if (settingsFile.lastModified() > shadowFile.lastModified() ) {
                setRootPasswordAndShadowHash( this.settings );
            }
        }

        logger.info("Initialized AdminManager");
    }

    /**
     * Return administrator settings.
     * 
     * @return
     *     AdminSettings object.
     */
    public AdminSettings getSettings()
    {
        AdminSettings currentSettings = this.settings;
        return currentSettings == null ? null : currentSettings.copyForReadback();
    }

    /**
     * Write administrator settings.
     * 
     * @param newSettings
     *     AdminSettings object.
     */
    public void setSettings( final AdminSettings newSettings )
    {
        try {
            scrubCaptivePortalOAuthSecret(newSettings);
        } catch (RuntimeException exception) {
            logger.warn("Rejected Captive Portal OAuth settings: {}", exception.getClass().getSimpleName());
            throw exception;
        } finally {
            newSettings.setCpOAuthClientSecret(null);
            newSettings.setCpOAuthClientSecretRedacted(null);
        }
        this.setSettings( newSettings, true );
    }

    /**
     * Return administrator settings in generic format.
     * @return AdminSettings object.
     */
    public AdminSettings getSettingsV2() {
        return getSettings();
    }

    /**
     * Write administrator settings format.
     * @param newSettings AdminSettings object in generic format.
     */
    public void setSettingsV2( final AdminSettings newSettings ) { 
        this.setSettings( newSettings );
    }

    /**
     * Persist internal administrator settings without reprocessing OAuth inputs.
     * 
     * @param newSettings
     *     AdminSettings object.
     * @param setRootPassword
     *     boolean.  If true, set the root password from these settings.  
     */
    private void setSettings( final AdminSettings newSettings, boolean setRootPassword )
    {
        newSettings.setCpOAuthClientSecret(null);
        newSettings.setCpOAuthClientSecretRedacted(null);

        /**
         * Save the settings
         */
        SettingsManager settingsManager = UvmContextFactory.context().settingsManager();
        try {
            settingsManager.save( System.getProperty("uvm.settings.dir") + "/" + "untangle-vm/" + "admin.js", newSettings );
        } catch (SettingsManager.SettingsException e) {
            logger.warn("Failed to save settings.",e);
            return;
        }

        /**
         * Change current settings
         */
        this.settings = newSettings;
        try {
            if (logger.isDebugEnabled())
                logger.debug("New Settings: \n{}", this.settings.toJSONString());} catch (Exception e) {}

        if ( setRootPassword )
            setRootPasswordAndShadowHash( this.settings );
    }
    
    /**
     * Return system version.
     * 
     * @return
     *     String of the ngfw version.  If developer system, this will be "DEVEL_VERSION".
     */
    public String getFullVersionAndRevision()
    {
        if (UvmContextFactory.context().isDevel())
            return "DEVEL-VERSION";

        try {
            String version = UvmContextImpl.context().execManager().execOutput("dpkg-query -f '${Version}\\n' -W untangle-vm");

            if (version == null)
                return "";
            else
                return version.replaceAll("(\\r|\\n)", "");
        } catch (Exception e) {
            logger.warn("Unable to fetch version",e);
        }

        /**
         * that method probably timed out
         * fall back to this method
         */
        return UvmContextImpl.context().getFullVersion();
    }

    /**
     * Return whether sytem has been modified from command line.
     * 
     * @return
     *     String of the following values:
     *     none         No history file exists.
     *     blessed      History exists but has been approved.
     *     yes (count)  History file exists and the count of imtems in it.
     */
    public String getModificationState()
    {
        File zshHistoryFile = new File("/root/.zsh_history");
        File blessedFile = new File(System.getProperty("uvm.conf.dir") + "/mods-blessed-flag");

        /* if there is no zsh_history file it obviously hasn't been modified */
        if (!zshHistoryFile.exists())
            return "none";

        /* if there is a zsh_history, but the blessed flag is newer these changes have been approved */
        if (blessedFile.exists() && blessedFile.lastModified() > zshHistoryFile.lastModified())
            return "blessed";

        List<?> zshContent; // List<String>
        try {
            String encoding = null;
            zshContent = (List<?>) FileUtils.readLines(zshHistoryFile, encoding);
        } catch (IOException e) {
            return "UNKNOWN";
        }

        return "yes (" + zshContent.size() + ")";
    }

    /**
     * Return number of reboots and crashes
     * 
     * @return
     *     String of the format "reboot_count (crash_count)"
     */
    public String getRebootCount()
    {
        try {
            String count = UvmContextImpl.context().execManager().execOutput(REBOOT_COUNT_SCRIPT);
        
            if (count == null)
                return "";
            else
                return count.replaceAll("(\\r|\\n)", "");
        } catch (Exception e) {
            logger.warn("Unable to fetch version",e);
        }

        return "Unknown";
    }
    
    /**
     * Return Linux kernel version.
     * 
     * @return
     *     String of the Linux kernel version.
     */
    public String getKernelVersion()
    {
        try {
            String version = UvmContextImpl.context().execManager().execOutput(KERNEL_VERSION_SCRIPT);
        
            if (version == null)
                return "";
            else
                return version.replaceAll("(\\r|\\n)", "");
        } catch (Exception e) {
            logger.warn("Unable to fetch version",e);
        }

        return "Unknown";
    }
    
    /**
     * Return email address of administrator (admin) user.
     * 
     * @return
     *     String of email address.
     */
    public String getAdminEmail()
    {
        try {
            for ( AdminUserSettings user : getSettings().getUsers() ) {
                if ( INITIAL_USER_LOGIN.equals( user.getUsername() ) )
                    return user.getEmailAddress();
            }
        } catch ( Exception e ) {
            logger.warn("Failed to find admin email", e);
        }
        return null;
    }

    /**
     * Return true if any admin users have weak password hashes
     *
     * @return
     *     true if any users have weak password hashes, false otherwise
     */
    public boolean getWeakPasswordHashes()
    {
        AdminSettings adminSettings = getSettings();

        if(adminSettings == null)
            return false;

        for ( AdminUserSettings user : adminSettings.getUsers() ) {
            String passwordHashBase64 = user.getPasswordHashBase64();
            if ( passwordHashBase64 != null && !"".equals(passwordHashBase64) )
                return true;
        }

        return false;
    }

    /**
     * Send adminstrator login result to event log.
     * 
     * @param login
     *        String username
     * @param local
     *        boolean.  If true, from 127.0.0.0, false otherwise.
     * @param clientAddress 
     *        Inet address.  Client login address.
     * @param succeeded
     *        boolean.  If true, login was succesful.  Otherwise false.
     * @param reason
     *        String.  Reason for login failure.
     */
    public void logAdminLoginEvent( String login, boolean local, InetAddress clientAddress, boolean succeeded, String reason )
    {
        AdminLoginEvent loginEvent = new AdminLoginEvent( login, local, clientAddress, succeeded, reason );
        UvmContextImpl.context().logEvent( loginEvent );
    }
    
    /**
     * This sets the root password in /etc/shadow
     * and also sets the 'passwordHashShadow' value in the settings to the same hash
     *
     * @param settings
     *        AdminSettings object containing administrator account to pull password.
     */
    private void setRootPasswordAndShadowHash( AdminSettings settings )
    {
        AdminUserSettings admin = null;

        for ( AdminUserSettings user : settings.getUsers() ) {
            if ( INITIAL_USER_LOGIN.equals( user.getUsername() ) ) {
                admin = user;
                break;
            }
        }

        if ( admin == null ) {
            logger.warn("No \"admin\" account - not setting root password");
            return;
        }
 
            
        String pass = admin.trans_getPassword();
        String passwordHashShadow = admin.getPasswordHashShadow();
        if ( pass != null ) {
            logger.info("Setting root password.");
                    
            ExecManagerResult result = UvmContextImpl.context().execManager().execCommand( "/usr/sbin/usermod", Arrays.asList("-p", passwordHashShadow, "root") );

            int exitCode = result.getResult();
            if ( exitCode != 0 ) {
                logger.warn( "Setting root password returned non-zero exit code: {}", exitCode );
            }

            String shadowHash = UvmContextImpl.context().execManager().execOutput("awk -F: '/root/ {print $2}' /etc/shadow");
            admin.setPasswordHashShadow( shadowHash.trim() );
            setSettings( settings, false ); // save settings but do not set root password again

        } else {
            if ( passwordHashShadow == null ) {
                passwordHashShadow = "!";
            }
            ExecManagerResult result = UvmContextImpl.context().execManager().execCommand( "/usr/sbin/usermod", Arrays.asList("-p", passwordHashShadow, "root") );
            int exitCode = result.getResult();
            if ( exitCode != 0 ) {
                logger.warn( "Setting root password returned non-zero exit code: {}", exitCode );
            }
        }
    }

    /**
     * Sanitize and validate Captive Portal OAuth fields on an outgoing settings POJO
     *
     * @param newSettings
     *     the settings about to be persisted (mutated in place).
     */
    private void scrubCaptivePortalOAuthSecret( AdminSettings newSettings )
    {
        String plaintextSecret = newSettings.transientGetCaptivePortalOAuthClientSecret();
        String submittedEncryptedSecret = newSettings.getCpOAuthEncryptedClientSecret();
        String clientId = StringUtils.trimToNull(newSettings.getCpOAuthClientId());
        boolean isCustom = newSettings.getCpOAuthCredentialMode() == AdminSettings.OAuthCredentialMode.CUSTOM;
        String storedEncryptedSecret = this.settings == null ? null : this.settings.getCpOAuthEncryptedClientSecret();

        String encryptedSecret = resolveCaptivePortalOAuthSecret(plaintextSecret, submittedEncryptedSecret, storedEncryptedSecret, isCustom);

        if (isCustom && (StringUtils.isBlank(clientId) || StringUtils.isBlank(encryptedSecret))) {
            throw new IllegalArgumentException("Captive Portal OAuth clientId and clientSecret are required for Custom credentials.");
        }

        newSettings.setCpOAuthClientId(clientId);
        newSettings.setCpOAuthEncryptedClientSecret(encryptedSecret);
    }

    /**
     * Resolve the secret to persist without changing the settings object.
     *
     * @param plaintextSecret plaintext replacement, blank to clear, or null for no replacement
     * @param submittedEncryptedSecret ciphertext submitted with the settings
     * @param storedEncryptedSecret existing ciphertext used when none is submitted
     * @param isCustom whether the submitted mode requires usable credentials
     * @return the resolved ciphertext, or null when cleared or unavailable
     */
    private String resolveCaptivePortalOAuthSecret( String plaintextSecret, String submittedEncryptedSecret, String storedEncryptedSecret, boolean isCustom )
    {
        if (StringUtils.isNotBlank(plaintextSecret)) {
            return encryptCaptivePortalOAuthSecret(plaintextSecret);
        }
        if (plaintextSecret != null) {
            return null;
        }

        String encryptedSecret = StringUtils.isBlank(submittedEncryptedSecret) ? storedEncryptedSecret : submittedEncryptedSecret;
        boolean requiresValidation = isCustom || !StringUtils.equals(encryptedSecret, storedEncryptedSecret);
        if (requiresValidation && StringUtils.isNotBlank(encryptedSecret) && StringUtils.isBlank(PasswordUtil.getDecryptPassword(encryptedSecret))) {
            throw new IllegalArgumentException("Captive Portal OAuth client secret could not be decrypted. Enter the secret again or import usable credentials.");
        }
        return encryptedSecret;
    }

    /**
     * Encrypt a plaintext replacement and reject unusable encryption output.
     *
     * @param plaintextSecret the nonblank plaintext replacement
     * @return the encrypted secret
     */
    private String encryptCaptivePortalOAuthSecret( String plaintextSecret )
    {
        String encryptedSecret = PasswordUtil.getEncryptPassword(plaintextSecret);
        if (StringUtils.isBlank(encryptedSecret)) {
            throw new IllegalStateException("Failed to encrypt Captive Portal OAuth client secret.");
        }
        return encryptedSecret;
    }

    /**
     * {@inheritDoc}
     *
     * @return JSON envelope string carrying the stored client ID and the
     *     existing PasswordUtil ciphertext, or null when nothing is configured
     *     or the envelope cannot be built.
     */
    public String exportCaptivePortalOAuthCredentials()
    {
        AdminSettings s = this.settings;
        if (s == null) return null;

        String clientId = s.getCpOAuthClientId();
        String enc = s.getCpOAuthEncryptedClientSecret();
        if (StringUtils.isBlank(clientId) || StringUtils.isBlank(enc)) {
            return null;
        }

        try {
            JSONObject envelope = new JSONObject();
            envelope.put("version", OAUTH_EXPORT_ENVELOPE_VERSION);
            envelope.put("kind", "captive-portal-google-oauth");
            envelope.put("clientId", clientId == null ? JSONObject.NULL : clientId);
            envelope.put("encryptedClientSecret", enc == null ? JSONObject.NULL : enc);
            return envelope.toString();
        } catch (org.json.JSONException e) {
            logger.warn("Failed to build Captive Portal OAuth export envelope.", e);
            return null;
        }
    }

    /**
     * {@inheritDoc}
     * @return Credential mode and public client ID, without client secrets.
     */
    public Map<String, String> getCaptivePortalOAuthConfig()
    {
        AdminSettings.OAuthCredentialMode mode = getCaptivePortalOAuthCredentialMode();
        if (mode == null) {
            throw new IllegalStateException("Captive Portal Google OAuth configuration is unavailable.");
        }
        Map<String, String> config = new HashMap<>();
        config.put("credentialMode", mode.name());
        config.put("clientId", this.settings.getCpOAuthClientId());
        return config;
    }

    /**
     * {@inheritDoc}
     * @param authorizationCode Code forwarded by the existing auth relay.
     * @return A map with either a verified email or a sanitized error.
     */
    public Map<String, String> getCaptivePortalOAuthEmail(String authorizationCode)
    {
        try {
            if (!CaptivePortalOAuthClient.isValidAuthorizationCode(authorizationCode)) {
                throw new CaptivePortalOAuthClient.ExchangeFailure("invalid authorization code");
            }
            AdminSettings.OAuthCredentialMode mode = getCaptivePortalOAuthCredentialMode();
            if (mode == null) {
                throw new CaptivePortalOAuthClient.ExchangeFailure("Google OAuth configuration is unavailable");
            }
            if (mode != AdminSettings.OAuthCredentialMode.CUSTOM) {
                throw new CaptivePortalOAuthClient.ExchangeFailure("Custom Google OAuth is not enabled");
            }
            UvmContext context = UvmContextFactory.context();
            UriManager uriManager = context == null ? null : context.uriManager();
            if (uriManager == null) {
                throw new CaptivePortalOAuthClient.ExchangeFailure("Google OAuth relay configuration is unavailable");
            }
            String clientId = this.settings.getCpOAuthClientId();
            String clientSecret = PasswordUtil.getDecryptPassword(this.settings.getCpOAuthEncryptedClientSecret());
            String redirectUri = uriManager.getUri("https://auth-relay.edge.arista.com/callback.php");
            return Map.of("email", CaptivePortalOAuthClient.getEmail(clientId, clientSecret, authorizationCode, redirectUri));
        } catch (CaptivePortalOAuthClient.ExchangeFailure failure) {
            String reason = failure.getMessage();
            logger.warn("Captive Portal Custom Google authentication failed ({}).", reason);
            return Map.of("error", reason);
        } catch (Exception exception) {
            logger.warn("Captive Portal Custom Google authentication failed ({}).", exception.getClass().getSimpleName());
            throw new IllegalStateException("Captive Portal Google authentication failed.");
        }
    }

    /**
     * Reads the configured credential mode if settings are available.
     * @return credential mode, or null if not available
     */
    private AdminSettings.OAuthCredentialMode getCaptivePortalOAuthCredentialMode()
    {
        AdminSettings currentSettings = this.settings;
        return currentSettings == null ? null : currentSettings.getCpOAuthCredentialMode();
    }

}
