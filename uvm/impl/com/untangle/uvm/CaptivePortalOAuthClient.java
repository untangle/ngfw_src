/** Custom Google OAuth support for captive portal authentication. */
package com.untangle.uvm;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Set;

import javax.net.ssl.HttpsURLConnection;

import org.apache.commons.lang3.StringUtils;
import org.json.JSONObject;
import org.json.JSONException;

/**
 * Exchanges custom Google OAuth credentials for a verified captive portal email.
 * Client secrets and access tokens stay within the Java backend.
 */
final class CaptivePortalOAuthClient
{
    private static final int TIMEOUT_MILLISECONDS = 10000;
    private static final int MAX_RESPONSE_BYTES = 65536;
    private static final int MAX_ERROR_RESPONSE_BYTES = 4096;
    private static final Set<String> LOGGABLE_ERROR_CODES = Set.of(
        "invalid_request", "invalid_client", "invalid_grant", "unauthorized_client",
        "unsupported_grant_type", "invalid_scope", "invalid_token", "insufficient_scope",
        "access_denied", "redirect_uri_mismatch", "server_error", "temporarily_unavailable");

    /** OAuth failure with a sanitized message suitable for appliance logs. */
    static final class ExchangeFailure extends IOException
    {
        /**
         * Creates a failure from a sanitized diagnostic.
         * @param message fixed diagnostic or whitelisted error code
         */
        ExchangeFailure(String message) { super(message); }
    }

    /** Prevents instantiation of this utility class. */
    private CaptivePortalOAuthClient() { }

    /**
     * Exchanges the authorization code for a token, then fetches the verified email.
     *
     * @param clientId configured Google client ID
     * @param clientSecret decrypted Google client secret
     * @param authorizationCode code forwarded by the existing relay callback
     * @param redirectUri same relay URI used in the authorization request
     * @return Google-verified email address
     * @throws IOException if validation fails or Google returns an error or invalid response
     */
    static String getEmail(String clientId, String clientSecret, String authorizationCode, String redirectUri) throws IOException
    {
        if (!validValue(clientId, 1024) || !validValue(clientSecret, 4096)
            || !isValidAuthorizationCode(authorizationCode) || !validValue(redirectUri, 4096)) {
            throw new ExchangeFailure("invalid configuration or authorization code");
        }

        String form = "grant_type=authorization_code&client_id=" + encode(clientId)
            + "&client_secret=" + encode(clientSecret)
            + "&code=" + encode(authorizationCode)
            + "&redirect_uri=" + encode(redirectUri);
        JSONObject tokens = request("https://oauth2.googleapis.com/token", form, null);
        String accessToken = stringOrNull(tokens, "access_token");
        if (!validValue(accessToken, 8192)) {
            throw new ExchangeFailure("token exchange: missing or invalid access_token");
        }
        if (!"Bearer".equalsIgnoreCase(stringOrNull(tokens, "token_type"))) {
            throw new ExchangeFailure("token exchange: missing or invalid token_type");
        }
        JSONObject user = request("https://www.googleapis.com/oauth2/v2/userinfo", null, accessToken);
        String email = stringOrNull(user, "email");
        if (!validValue(email, 320)) {
            throw new ExchangeFailure("userinfo: missing or invalid email");
        }
        if (!Boolean.TRUE.equals(user.opt("verified_email"))) {
            throw new ExchangeFailure("userinfo: email is not verified");
        }
        return email;
    }

    /**
     * Checks the authorization code before credentials are used.
     * @param authorizationCode code forwarded by the existing relay callback
     * @return true if the code passes local input validation
     */
    static boolean isValidAuthorizationCode(String authorizationCode)
    {
        return validValue(authorizationCode, 8192);
    }

    /**
     * Reads a JSON string without converting other value types to text.
     * @param response parsed response object
     * @param key field name
     * @return the string value, or null if missing or not a string
     */
    private static String stringOrNull(JSONObject response, String key)
    {
        Object value = response.opt(key);
        return value instanceof String ? (String) value : null;
    }

    /**
     * Checks that a value is nonblank and contains no control characters.
     * @param value value to validate
     * @param maximumLength maximum allowed length
     * @return true if the value passes validation
     */
    private static boolean validValue(String value, int maximumLength)
    {
        if (StringUtils.isBlank(value) || value.length() > maximumLength) return false;
        for (int index = 0; index < value.length(); index++) {
            if (Character.isISOControl(value.charAt(index))) return false;
        }
        return true;
    }

    /**
     * Encodes one UTF-8 form field value.
     * @param value value to encode
     * @return encoded value
     * @throws IOException if UTF-8 encoding is unavailable
     */
    private static String encode(String value) throws IOException
    {
        return URLEncoder.encode(value, StandardCharsets.UTF_8.name());
    }

    /**
     * Sends a form POST when form is supplied, otherwise a bearer-authenticated GET.
     * Callers supply fixed Google HTTPS endpoints; redirects are disabled, and
     * timeouts and a response size limit bound each request.
     * @param endpoint fixed Google HTTPS endpoint
     * @param form encoded POST body, or null for GET
     * @param accessToken bearer token for GET, or null for POST
     * @return parsed JSON response
     * @throws IOException if the request fails or returns an invalid or oversized response
     */
    private static JSONObject request(String endpoint, String form, String accessToken) throws IOException
    {
        String stage = form != null ? "token exchange" : "userinfo";
        HttpsURLConnection connection = null;
        try {
            connection = (HttpsURLConnection) new URL(endpoint).openConnection();
            connection.setConnectTimeout(TIMEOUT_MILLISECONDS);
            connection.setReadTimeout(TIMEOUT_MILLISECONDS);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setRequestProperty("Accept", "application/json");
            if (form != null) {
                byte[] body = form.getBytes(StandardCharsets.UTF_8);
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
                connection.setFixedLengthStreamingMode(body.length);
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(body);
                }
            } else {
                connection.setRequestProperty("Authorization", "Bearer " + accessToken);
            }
            int status = connection.getResponseCode();
            if (status != 200) {
                String code = status == 400 || status == 401 ? readErrorCode(connection, stage) : null;
                String reason = stage + ": HTTP " + status + (code == null ? "" : " (" + code + ")");
                if (form != null && (status == 401 || "invalid_client".equals(code))) {
                    reason += ". Verify that Client ID and Client Secret are correctly configured";
                }
                throw new ExchangeFailure(reason);
            }
            JSONObject response = readResponse(connection.getInputStream(), MAX_RESPONSE_BYTES, stage);
            if (response.has("error")) {
                String code = loggableErrorCode(response);
                throw new ExchangeFailure(stage + ": HTTP 200 (" + (code == null ? "unrecognized provider error" : code) + ")");
            }
            return response;
        } catch (ExchangeFailure exception) {
            throw exception;
        } catch (IOException exception) {
            throw new ExchangeFailure(stage + ": " + exception.getClass().getSimpleName());
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    /**
     * Tries to classify an HTTP error without retaining the response body or description.
     * @param connection connection returning the error
     * @param stage fixed request stage for diagnostics
     * @return recognized OAuth error code, or null if unavailable
     */
    private static String readErrorCode(HttpsURLConnection connection, String stage)
    {
        InputStream error = connection.getErrorStream();
        if (error == null) return null;
        try {
            return loggableErrorCode(readResponse(error, MAX_ERROR_RESPONSE_BYTES, stage));
        } catch (IOException exception) {
            return null;
        }
    }

    /**
     * Returns an OAuth error code only if it is on the logging allowlist.
     * @param response parsed provider response
     * @return recognized error code, or null
     */
    private static String loggableErrorCode(JSONObject response)
    {
        String code = stringOrNull(response, "error");
        return code != null && LOGGABLE_ERROR_CODES.contains(code) ? code : null;
    }

    /**
     * Reads a bounded JSON object and closes the response stream.
     * @param stream response stream
     * @param maximumBytes maximum response size
     * @param stage fixed request stage for diagnostics
     * @return parsed response
     * @throws IOException if the response cannot be read, is oversized, or is malformed
     */
    private static JSONObject readResponse(InputStream stream, int maximumBytes, String stage) throws IOException
    {
        if (stream == null) {
            throw new ExchangeFailure(stage + ": missing response body");
        }
        try (InputStream input = stream) {
            byte[] body = input.readNBytes(maximumBytes + 1);
            if (body.length > maximumBytes) {
                throw new ExchangeFailure(stage + ": response exceeded the size limit");
            }
            try {
                return new JSONObject(new String(body, StandardCharsets.UTF_8));
            } catch (JSONException exception) {
                throw new ExchangeFailure(stage + ": malformed JSON response");
            }
        }
    }
}
