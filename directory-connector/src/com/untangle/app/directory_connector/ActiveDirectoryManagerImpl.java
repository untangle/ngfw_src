/**
 * $Id$
 */
package com.untangle.app.directory_connector;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.LinkedList;
import java.util.Collections;
import java.util.Objects;
import org.apache.commons.lang3.StringUtils;

import javax.naming.ServiceUnavailableException;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.LogManager;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * ActiveDirectoryManagerImpl provides the API implementation of all Active Directory related functionality
 */
public class ActiveDirectoryManagerImpl
{
    private final Logger logger = LogManager.getLogger(getClass());

    /**
     * This is just a copy of the current settings being used
     */
    private volatile ActiveDirectorySettings currentSettings;

    /**
     * The app that owns this manager
     */
    private DirectoryConnectorApp app;

    /**
     * List of LDAP adapters
     */
    private volatile List<ActiveDirectoryLdapAdapter> adAdapters = new LinkedList<>();

    /**
     * Initialize AD manager
     *
     * @param settings  Active directory settings.
     * @param app       Directory Connector Application
     */
    public ActiveDirectoryManagerImpl( ActiveDirectorySettings settings, DirectoryConnectorApp app )
    {
        this.app = app;

        setSettings( settings );
    }

    /**
     * Configure AD settings.
     *
     * Includes building the server adapters.
     *
     * @param settings  Active Directory settings.
     */
    void setSettings( ActiveDirectorySettings settings )
    {
        List<ActiveDirectoryLdapAdapter> adapters = new LinkedList<>();
        for(ActiveDirectoryServer adsSettings : settings.getServers()){
            adapters.add( new ActiveDirectoryLdapAdapter( adsSettings, app == null ? null : app.ldapsPublicRoots() ) );
        }
        this.currentSettings = settings;
        this.adAdapters = adapters;
    }

    /**
     * Get user entries from all servers.
     *
     * @param domain
     *  Domain to pull users from.
     * @return List of users
     * @throws ServiceUnavailableException
     *  If unable to contact server
     */
    public List<UserEntry> getUserEntries(String domain)
        throws ServiceUnavailableException
    {
        List<UserEntry> userList = new LinkedList<>();

        for(ActiveDirectoryLdapAdapter adAdapter : this.adAdapters){
            if(adAdapter == null){
                continue;
            }
            if(!adAdapter.getSettings().getEnabled()){
                continue;
            }
            if(domain != null && !adAdapter.getSettings().getDomain().equals(domain)){
                continue;
            }

            try {
                userList.addAll(adAdapter.listAll());
            } catch (ServiceUnavailableException x) {
                logger.warn("Unable to query Active Directory Users.",x);
            }
        }

        Collections.sort(userList);

        return userList;
    }

    /**
     * Get domains from settings
     *
     * @return
     *  List of string of domain names.
     */
    public List<String> getDomains(){
        LinkedList<String> domains = new LinkedList<>();

        for(ActiveDirectoryLdapAdapter adAdapter : this.adAdapters){
            if(adAdapter == null){
                continue;
            }
            if(!adAdapter.getSettings().getEnabled()){
                continue;
            }
            domains.push(adAdapter.getSettings().getDomain());
        }
        return domains;
    }

    /**
     * Retrieves the List of enabled and active ActiveDirectoryLdapAdapter.
     * @return List of enabled ActiveDirectoryLdapAdapter
     */
    public List<ActiveDirectoryLdapAdapter> getAdapters() {
        return this.adAdapters.stream()
                .filter(adAdapter -> {
                    try {
                        return adAdapter != null
                                && StringUtils.isNotEmpty(adAdapter.getSettings().getLDAPHost())
                                && StringUtils.isNotEmpty(adAdapter.getSettings().getDomain())
                                && adAdapter.getSettings().getEnabled()
                                && adAdapter.listAll() != null; 
                    } catch (ServiceUnavailableException e) {
                        logger.warn("Unable to query Active Directory Groups.",e);
                        return false;
                    }
                })
                .collect(Collectors.toCollection(LinkedList::new));
    }

    /**
     * Get user entries from all servers
     *
     * @param domain
     *  Name of domain to pull.
     * @param groupName 
     *  Group to search.
     * @return
     *  List of user entries
     * @throws ServiceUnavailableException
     *  If unable to contact server.
     */
    public List<UserEntry> getGroupUsers( String domain, String groupName )
        throws ServiceUnavailableException
    {
        for(ActiveDirectoryLdapAdapter adAdapter : this.adAdapters){
            if(adAdapter == null){
                continue;
            }
            if(!adAdapter.getSettings().getEnabled()){
                continue;
            }
            if(domain != null && !adAdapter.getSettings().getDomain().equals(domain)){
                continue;
            }

            try {
                return adAdapter.listGroupUsers(groupName);
            }  catch (ServiceUnavailableException x) {
                logger.warn("Unable to query Active Directory Groups.",x);
            }
        }

        return new LinkedList<>();
    }

    /**
     * Get group entries from all servers
     *
     * @param domain
     *  Domain name to search.
     * @param fetchMemberOf
     *  If true, pull user entires too.
     * @return List of groups
     */
    public List<GroupEntry> getGroupEntries( String domain, boolean fetchMemberOf )
    {
        List<GroupEntry> groupList = new LinkedList<>();

        for(ActiveDirectoryLdapAdapter adAdapter : this.adAdapters){
            if(adAdapter == null){
                continue;
            }
            if(!adAdapter.getSettings().getEnabled()){
                continue;
            }
            if(domain == StringUtils.EMPTY || StringUtils.isEmpty(adAdapter.getSettings().getLDAPHost())){
                continue;
            }
            if(domain != null && !adAdapter.getSettings().getDomain().equals(domain)){
                continue;
            }

            try {
                groupList.addAll(adAdapter.listAllGroups(fetchMemberOf));
            } catch (ServiceUnavailableException x) {
                logger.warn("Unable to query Active Directory group.", x);
            }
        }

        Collections.sort(groupList);
        return groupList;
    }

    public static enum STATUS_RESULTS{
        PASS,
        WARN_QUERY_NO_USERS,
        FAIL_EMPTY_SETTINGS,
        FAIL_QUERY,
        AUTH_QUERY_FAIL,
        FAIL_QUERY_NONE,
        FAIL_QUERY_REFERRAL
    }

    /**
     * Get AD server status with the specified server settings.
     *
     * @param testServerSettings Server settings to test.
     * @return JSON object indicating status of test.
     */
    public JSONObject getStatusForSettings( ActiveDirectoryServer testServerSettings )
    {
        JSONObject status = new JSONObject();

        int userCount = 0;
        int groupCount = 0;
        ActiveDirectoryLdapAdapter tempAdAdapter = null;
        STATUS_RESULTS statusResult = STATUS_RESULTS.PASS;
        try {
            if (testServerSettings == null ){
                statusResult = STATUS_RESULTS.FAIL_EMPTY_SETTINGS;
                throw new IllegalArgumentException("Directory Test settings are required");
            }
            List<String> ouFilters = testServerSettings.getOUFilters();
            String ouFiltersString = "";
            if(ouFilters != null){                
                for(String ouFilter : ouFilters){
                    ouFiltersString += (ouFiltersString.length() > 0 ? "," : "") + ouFilter;
                }
            }
            logger.info("Testing Active Directory settings for (" +
                        "server='" + testServerSettings.getLDAPHost() + "', " +
                        "secure='" + testServerSettings.getLDAPSecure() + "', " +
                        "port='" + testServerSettings.getLDAPPort() + "', " +
                        "superuser='" + testServerSettings.getSuperuser() + "', " +
                        "domain='" + testServerSettings.getDomain() + "', " +
                        "ou_filters='" + ouFiltersString + "')");

            // Candidate tests cannot authorize a new connection with grandfathered Trust-All settings.
            tempAdAdapter = getAdapterForTest(testServerSettings);
            try (LdapAdapter.ServiceContext service = tempAdAdapter.openServiceContext()) {
                userCount = tempAdAdapter.listAll(service).size();
                groupCount = tempAdAdapter.listAllGroups(false, service).size();
            }
            statusResult = userCount == 0 ? STATUS_RESULTS.WARN_QUERY_NO_USERS : STATUS_RESULTS.PASS;
        } catch (Exception e) {
            if (testServerSettings != null && testServerSettings.getLDAPSecure() &&
                LdapsValidationMode.PKI.name().equals(testServerSettings.getCertificateValidationMode()) &&
                !LdapAdapter.ldapsValidationDisabled()) {
                LdapsFailure failure = e instanceof IllegalArgumentException ?
                    new LdapsFailure(LdapsFailure.Code.TRUST_INPUT) : LdapsFailure.classify(e);
                e = failure.namingException();
                try { status.put("errorCode", "LDAPS_" + failure.code().name()); }
                catch (Exception ignored) { }
            }
            logger.warn("Active Directory Test Failure", e);
            try{
                if(e instanceof javax.naming.AuthenticationException){
                    statusResult = STATUS_RESULTS.AUTH_QUERY_FAIL;
                }else if(e.toString().contains("DSID-03100238")){
                    statusResult = STATUS_RESULTS.FAIL_QUERY_NONE;
                }else if(e.toString().contains("DSID-0310082F")){
                    statusResult = STATUS_RESULTS.FAIL_QUERY_REFERRAL;
                }else if(e.toString().contains("49 - 80090308")){
                    statusResult = STATUS_RESULTS.AUTH_QUERY_FAIL;
                }else if(testServerSettings != null){
                    statusResult = STATUS_RESULTS.FAIL_QUERY;
                }
                status.put("extras", e.toString());
            }catch(Exception je){
                logger.warn("Unable to set status:", je);
            }
        }finally{
            try{
                status.put("status", statusResult);
                status.put("userCount", userCount);
                // The test dialog joins this array even when validation fails before adapter creation.
                status.put("searchBases", new JSONArray());
                if(tempAdAdapter != null){
                    status.put("searchBases", tempAdAdapter.getSearchBases());
                    if (statusResult == STATUS_RESULTS.PASS || statusResult == STATUS_RESULTS.WARN_QUERY_NO_USERS) {
                        status.put("groupCount", groupCount);
                    }
                }
            }catch(Exception je){
                logger.warn("Unable to set status:", je);
            }
        }
        return status;
    }

    /**
     * Test matching saved legacy endpoints, using a separate adapter for edited credentials.
     * An empty editor password retains the saved password, including when the username changes.
     * Other secure candidates must request PKI, never inherit Trust-All from a supplied ID.
     *
     * @param candidate Server settings supplied by the Test dialog.
     * @return An adapter authorized for the candidate's endpoint and credentials.
     * @throws ServiceUnavailableException If a secure candidate cannot use its requested trust mode.
     */
    private ActiveDirectoryLdapAdapter getAdapterForTest(ActiveDirectoryServer candidate)
        throws ServiceUnavailableException
    {
        if (!candidate.getLDAPSecure() || LdapsValidationMode.PKI.name().equals(candidate.getCertificateValidationMode())) {
            candidate = LdapsSettings.normalizeForTest(candidate, currentSettings);
            return new ActiveDirectoryLdapAdapter(candidate, app == null ? null : app.ldapsPublicRoots());
        }
        if (LdapsValidationMode.LEGACY_INSECURE.name().equals(candidate.getCertificateValidationMode()) &&
            candidate.getRecordId() != null) {
            for (ActiveDirectoryLdapAdapter adapter : this.adAdapters) {
                ActiveDirectoryServer saved = adapter.getSettings();
                if (saved.getLDAPSecure() &&
                    LdapsValidationMode.LEGACY_INSECURE.name().equals(saved.getCertificateValidationMode()) &&
                    candidate.getRecordId().equals(saved.getRecordId()) &&
                    Objects.equals(candidate.getLDAPHost(), saved.getLDAPHost()) &&
                    candidate.getLDAPPort() == saved.getLDAPPort() &&
                    Objects.equals(candidate.getDomain(), saved.getDomain()) &&
                    Objects.equals(candidate.getEncrSupUserPass(), saved.getEncrSupUserPass()) &&
                    candidate.getAzure() == saved.getAzure() &&
                    candidate.getOUFilters().equals(saved.getOUFilters())) {
                    if (Objects.equals(candidate.getSuperuser(), saved.getSuperuser()) &&
                        StringUtils.isEmpty(candidate.getSuperuserPass())) return adapter;
                    // Test edited credentials without changing or falling back to saved credentials.
                    ActiveDirectoryServer testSettings = org.apache.commons.lang3.SerializationUtils.clone(saved);
                    testSettings.setSuperuser(candidate.getSuperuser());
                    if (StringUtils.isNotEmpty(candidate.getSuperuserPass())) {
                        testSettings.setSuperuserPass(candidate.getSuperuserPass());
                    }
                    return new ActiveDirectoryLdapAdapter(testSettings);
                }
            }
        }
        throw new ServiceUnavailableException("Directory Test requires PKI certificate validation for new or changed LDAPS settings");
    }

    /**
     * Perform authentication against all servers with the specified username and password.
     *
     * @param username Username to authenticate.
     * @param pwd Password for the user.
     * @return true if authenticated against a server, false if not.
     */
    public boolean authenticate( String username, String pwd )
    {
        if (StringUtils.isEmpty(username) || StringUtils.isEmpty(pwd)) return false;
        String authUsername = username;
        String authDomain = null;
        if(username.contains("\\")){
            String[] domainUsername = username.split("\\\\");
            authDomain = domainUsername[0];
            authUsername = domainUsername[1];
        }
        if(username.contains("@")){
            String[] domainUsername = username.split("@");
            authUsername = domainUsername[0];
            authDomain = domainUsername[1];
        }

        List<ActiveDirectoryLdapAdapter> candidates = new LinkedList<>();
        boolean pkiEligible = false;
        //Check all the AD servers before failing the authentication. 
        //If any AD server is available, allow the authentication to pass.
        for(ActiveDirectoryLdapAdapter adAdapter : this.adAdapters){
            if(adAdapter == null){
                continue;
            }
            if(!adAdapter.getSettings().getEnabled()){
                continue;
            }
            if(!adAdapter.getSettings().getAzure()){
                /**
                 * Azure usernames can be in different domains, so don't do specific matching.
                 */
                if(authDomain != null ){
                    if(!adAdapter.getSettings().getDomain().equals(authDomain) &&
                    !adAdapter.getSettings().getDomain().startsWith(authDomain+".") ){
                        continue;
                    }
                }
            }

            candidates.add(adAdapter);
            pkiEligible |= isPki(adAdapter);
        }

        // Eligibility depends on configuration, never reachability or a successful policy build.
        // Consumers' stripped-username retries enter here again with the same rule.
        for (ActiveDirectoryLdapAdapter adAdapter : candidates) {
            if (pkiEligible && !isPki(adAdapter)) continue;

            try {
                if(adAdapter.authenticate(adAdapter.getSettings().getAzure() ? username : authUsername, pwd)) {
                    return true;
                }
            } catch (ServiceUnavailableException x) {
                logger.warn("Active Directory authenticate failed: ", x);
            }
        }

        return false;
    }

    /**
     * Identify configured PKI records even when their policy or endpoint is unavailable.
     *
     * @param adapter Candidate adapter.
     * @return Whether this record selects PKI LDAPS, independently of the recovery flag.
     */
    private boolean isPki(ActiveDirectoryLdapAdapter adapter)
    {
        return adapter.getSettings().getLDAPSecure() &&
            LdapsValidationMode.PKI.name().equals(adapter.getSettings().getCertificateValidationMode());
    }

    /**
     * Convert list of strings to a single string for the purpose of...what?
     *
     * @param input Input list.
     * @return String of list joined by commas.
     */
    private String listToString(List<String> input) 
    {
        StringBuffer sb = new StringBuffer();
        int index = 0;
        for (String s: input) {
            if ( index > 0) {
                sb.append(",");
            }
            sb.append(s);
            index++;
        }
        return sb.toString();
    }

    /**
     * Get user entries in JSON array format, suitable for UI display.
     *
     * @param domain
     *      Domain to query.  If null, all domains.
     * @return JSONArray of users with each entry containing fields uid, domain.
     * @throws ServiceUnavailableException
     *  If server is unreachable
     */
    public JSONArray getUsers( String domain)
        throws ServiceUnavailableException
    {
        JSONArray result = new JSONArray();
    
        for(ActiveDirectoryLdapAdapter adAdapter : this.adAdapters){
            if(adAdapter == null){
                continue;
            }
            if(!adAdapter.getSettings().getEnabled()){
                continue;
            }
            
            if(domain ==  StringUtils.EMPTY ||  StringUtils.isEmpty(adAdapter.getSettings().getLDAPHost())){
                continue;
            }
            if(domain != null && !adAdapter.getSettings().getDomain().equals(domain)){
                continue;
            }

            try {
                for(UserEntry user : adAdapter.listAll()){
                    try{
                        JSONObject jsonUser = new JSONObject();
                        jsonUser.put("uid", user.getUid());
                        jsonUser.put("groups", app.memberOfGroup(user.getUid(), domain));
                        jsonUser.put("domain", adAdapter.getSettings().getDomain());
                        result.put(jsonUser);
                    } catch (Exception x){
                        logger.warn("Unable to query Active Directory Users.",x);
                    }
                }

            } catch (ServiceUnavailableException x) {
                logger.warn("Unable to query Active Directory Users.",x);
            }
        }
        return result;
    }

}
