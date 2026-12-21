from mod_python import apache
from mod_python import util
from mod_python import Cookie
import html
import sys

if "@PREFIX@" != '':
    sys.path.insert(0, '@PREFIX@/usr/lib/python3/dist-packages')

from uvm import Uvm
import urllib.request, urllib.parse, urllib.error
import pprint
import time
import uvm.i18n_helper

from urllib.parse import urlparse

from uvm import settings_reader

_trans = uvm.i18n_helper.get_translation('untangle')
_ = getattr(_trans, 'lgettext', _trans.gettext)

# Dictionary of Oauth providers by name, each with the following fields:
# platform  Identifier to pass to auth-relay
# method    Captive Portal application method name to register the session
OAUTH_PROVIDERS = {
    "GOOGLE": {
        "platform": "365238258169-6k7k0ett96gv2c8392b9e1gd602i88sr.apps.googleusercontent.com",
        "method": "googleLogin",
        "uri": "https://accounts.google.com/o/oauth2/v2/auth?client_id=$.GoogleClientId.$&redirect_uri=$.AuthRelayUri.$&response_type=code&scope=email&state=$.GoogleState.$"
    },
    "MICROSOFT": {
        "platform": "f8285e96-b240-4036-8ea5-f37cf6b981bb",
        "method": "microsoftLogin",
        "uri" : "https://login.microsoftonline.com/common/oauth2/v2.0/authorize?client_id=f8285e96-b240-4036-8ea5-f37cf6b981bb&redirect_uri=$.AuthRelayUri.$&response_type=code&scope=openid%20User.Read&state=$.MicrosoftState.$"
    },
    "ANY_OAUTH": {
        "platform": None,
        "method": None,
        "uri": None
    }
}

## PythonOption ApplicationPath /
#mod_python.session.application_path /

PSOCookieSession_Path = "/"
_LOGIN_FAILURE_PAGE = "<HTML><HEAD><TITLE>Login Failure</TITLE></HEAD><BODY><H1>{}</H1></BODY></HTML>"
_CAPTURE_CONFIGURATION_ERROR = ("<html><head><title>Captive Portal Error</title></head>"
                                "<body><h2>Invalid Captive Portal configuration</h2></body></html>")

class HandlerCookie:
    cookie_key = "__ngfwcp"
    def __init__(self,req,appid=None):
        self.req = req
        if appid == None:
            args = _split_args(self.req.args);
            appid = args['APPID']
        self.captureSettings = _load_capture_settings(self.req,appid)
        self.cookie = Cookie.get_cookies(self.req, Class=Cookie.MarshalCookie, secret=str(self.captureSettings["secretKey"]))

    def is_valid(self):
        if self.get_field("username") != None:
            return True

        return False

    def get_field(self,key):
        value = self.cookie.get(self.cookie_key, None)
        if value:
            if ((type(value) is Cookie.MarshalCookie) and
                key in value.value ):
                return value.value[key]
        return None

    def set(self,username):
        value = {
            "username": username
        }
        cookie = Cookie.MarshalCookie(self.cookie_key, value, secret=str(self.captureSettings["secretKey"]))
        cookie.path = "/"
        cookie.expires = time.time() + int(self.captureSettings["sessionCookiesTimeout"])
        Cookie.add_cookie(self.req, cookie)

    def expire(self):
        value = {}
        cookie = Cookie.MarshalCookie(self.cookie_key, value, secret=str(self.captureSettings["secretKey"]))
        cookie.path = "/"
        cookie.expires = 0
        Cookie.add_cookie(self.req, cookie)

#-----------------------------------------------------------------------------
# This is the default function that gets called when a client is redirected
# to the captive portal because they have not yet authenticated.

def index(req):

    # get the original destination and other arguments passed
    # in the URL when the redirect was generated
    args_keys = ['AUTHCODE', 'AUTHMODE', 'APPID', 'METHOD', 'NONCE', 'HOST','URI']
    args = _split_args(req.args);
    for key in args_keys:
        if not key in args:
            args[key] = "Empty"
        else:
            if type(args[key]) == bytes:
                args[key] = args[key].decode('utf-8')

    # load the configuration data
    appid = args['APPID']
    captureSettings = _load_capture_settings(req,appid)
    if not isinstance(captureSettings, dict):
        return _CAPTURE_CONFIGURATION_ERROR
    captureApp = None

    authcode = args['AUTHCODE']
    authenticationType = captureSettings.get("authenticationType")
    authmode = authenticationType if args['AUTHMODE'] == "Empty" else args['AUTHMODE']
    custom_google = False

    if (authenticationType in ("GOOGLE", "ANY_OAUTH") and authmode == "GOOGLE"
            and (authcode != "Empty" or "ERROR" in args)):
        try:
            captureApp = _load_rpc_manager(appid)
            custom_google = _get_google_oauth_config(captureApp)["credentialMode"] == "CUSTOM"
        except Exception:
            return _google_oauth_failure(req)
        if custom_google and "ERROR" in args:
            return _google_oauth_failure(req)

    if (authcode != "Empty"):
        uri_base = None
        if authenticationType in list(OAUTH_PROVIDERS.keys()):
            alt_raw = None
            if custom_google:
                try:
                    address = req.get_remote_host(apache.REMOTE_NOLOOKUP, None)
                    if not isinstance(address, str) or not address.strip():
                        return _google_oauth_failure(req, "Client address is unavailable.")
                    result = captureApp.getGoogleOAuthEmail(urllib.parse.unquote_plus(authcode))
                    if not isinstance(result, dict):
                        return _google_oauth_failure(req)
                    if "map" in result and "error" not in result:
                        if result.keys() - {"map", "javaClass"} or not isinstance(result["map"], dict):
                            return _google_oauth_failure(req)
                        result = result["map"]
                    if "error" in result:
                        return _google_oauth_failure(req, result["error"])
                    alt_raw = result.get("email")
                    if result.keys() != {"email"} or not isinstance(alt_raw, str) or not alt_raw.strip():
                        return _google_oauth_failure(req)
                except Exception:
                    return _google_oauth_failure(req)
            else:
                ut = Uvm().getUvmContext().uriManager().getUriTranslationByHost("auth-relay.edge.arista.com")
                port = ""
                if ut['port'] != -1:
                    ut['port'] = ":" + str(ut['port'])
                uri_base = ut['scheme'] + '://' + ut['host'] + port + "/cgi-bin/getClientToken?authPlatform={authPlatform}&authCode={authCode}&authRelay=true"

                if authmode in OAUTH_PROVIDERS and OAUTH_PROVIDERS[authmode] is not None and OAUTH_PROVIDERS[authmode]["platform"] is not None:
                    # Call the relay server with the authcode that was returned to the client
                    # This will confirm the user is actually authenticated and return the email address
                    alt_res = urllib.request.urlopen(str(urlparse(uri_base.format(authPlatform=OAUTH_PROVIDERS[authmode]["platform"], authCode=authcode)).geturl()))
                    alt_raw = alt_res.read().decode()

            if not custom_google and (alt_raw is None or "ERROR:" in alt_raw):
                ## Authentication failure.
                if alt_raw is None:
                    alt_raw = f"Unknown authmode: {authmode}"
                return _LOGIN_FAILURE_PAGE.format(alt_raw)

            nonce = args['NONCE']
            host = args['HOST']
            uri = args['URI']
            raw = urllib.parse.unquote(uri)
            if custom_google:
                try:
                    login_result = captureApp.googleLogin(address, alt_raw)
                    if type(login_result) is not int or login_result != 0:
                        return _google_oauth_failure(req)
                except Exception:
                    return _google_oauth_failure(req)
            else:
                address = req.get_remote_host(apache.REMOTE_NOLOOKUP,None)
                if captureApp == None:
                    captureApp = _load_rpc_manager(appid)
                loginMethod=getattr(captureApp,OAUTH_PROVIDERS[authmode]["method"])
                loginMethod(address, alt_raw)

            redirectUrl = captureSettings.get('redirectUrl')
            if (redirectUrl != None and len(redirectUrl) != 0 and (not redirectUrl.isspace())):
                # Use redirect URI
                target = str(redirectUrl)
            else:
                if ((host == 'Empty') or (uri == 'Empty')):
                    # No host or URI
                    page = "<HTML><HEAD><TITLE>Login Success</TITLE></HEAD><BODY><H1>Login Success</H1></BODY></HTML>"
                    return(page)

                raw = urllib.parse.unquote(uri)
                if (nonce == 'a1b2c3d4e5f6'):
                    scheme = "https"
                else:
                    scheme = "http"
                target = f"{scheme}://{host}{raw}"
            redirectUrl = captureSettings.get('redirectUrl')
            util.redirect(req, target)

            return

    # if configured for any OAuth provider create and return the selection page
    if (captureSettings.get("authenticationType") == "ANY_OAUTH"):
        page = _generate_page(req,captureSettings,args)
        return(page)

    if captureSettings.get("sessionCookiesEnabled") == True and 'Cookie' in req.headers_in:
        cookie = HandlerCookie(req)
        if cookie.get_field("username") != None:
            # Process cookie if exists.
            address = req.get_remote_host(apache.REMOTE_NOLOOKUP,None)

            if captureApp == None:
                captureApp = _load_rpc_manager(appid)
            if captureApp.isUserInCookieTable(address,cookie.get_field("username")):
                # User was found in expired cookie table.
                captureApp.removeUserFromCookieTable(address)
                cookie.expire()
            elif ((cookie != None) and
                (cookie.is_valid() == True) and
                (captureApp.userLogin(address,cookie.get_field("username")) == 0)):
                # Cookie checks out.  Active them, let them through.
                redirectUrl = captureSettings.get('redirectUrl')
                if (redirectUrl != None and len(redirectUrl) != 0 and (not redirectUrl.isspace())):
                    target = str(redirectUrl)
                else:
                    nonce = args['NONCE']
                    host = args['HOST']
                    uri = args['URI']
                    raw = urllib.parse.unquote(uri)
                    if ((host == 'Empty') or (uri == 'Empty')):
                        page = "<HTML><HEAD><TITLE>Login Success</TITLE></HEAD><BODY><H1>Login Success</H1></BODY></HTML>"
                        return(page)
                    if (nonce == 'a1b2c3d4e5f6'):
                        target = str("https://" + host + raw)
                    else:
                        target = str("http://" + host + raw)
                util.redirect(req, target)
                return

    # Custom pages are no longer supported. Legacy CUSTOM settings are
    # normalized when settings are loaded; all requests use a built-in page.
    return(_generate_page(req,captureSettings,args))

#-----------------------------------------------------------------------------
# Called as a POST method by authpage.html when the Login button is clicked.
# Arguments include username and password along with several hidden fields
# that store the details of the page originally requested.

def authpost(req,username=None,password=None,method=None,nonce=None,appid=None,host=None,uri=None):
    # On Python 3.11, mod_python FieldStorage returns bytes keys
    if username is None or method is None:
        fields = _get_form_fields(req)
        if username is None: username = fields.get('username', '')
        if password is None: password = fields.get('password', '')
        if method is None: method = fields.get('method', '')
        if nonce is None: nonce = fields.get('nonce', '')
        if appid is None: appid = fields.get('appid', '')
        if host is None: host = fields.get('host', '')
        if uri is None: uri = fields.get('uri', '')
    if type(username) == bytes:
        username = username.decode('utf-8')
    if type(password) == bytes:
        password = password.decode('utf-8')
    if type(method) == bytes:
        method = method.decode('utf-8')
    if type(nonce) == bytes:
        nonce = nonce.decode('utf-8')
    if type(host) == bytes:
        host = host.decode('utf-8')
    if type(uri) == bytes:
        uri = uri.decode('utf-8')

    # get the network address of the client
    address = req.get_remote_host(apache.REMOTE_NOLOOKUP,None)

    # load the app settings
    captureSettings = _load_capture_settings(req,appid)

    # setup the uvm and retrieve the app object so we can make the RPC call
    captureApp = _load_rpc_manager(appid)

    # call the app to authenticate the user
    authResult = captureApp.userAuthenticate(address, username, urllib.parse.quote(password))

    # on successful login redirect to the redirectUrl if not empty
    # otherwise send them to the page originally requested
    if (authResult == 0):
        if captureSettings.get("sessionCookiesEnabled") == True:
            # Hand the user a cookie
            cookie = HandlerCookie(req,appid)
            cookie.set(username)
        redirectUrl = captureSettings.get('redirectUrl')
        if (redirectUrl != None and len(redirectUrl) != 0 and (not redirectUrl.isspace())):
            target = str(redirectUrl)
        else:
            if ((host == 'Empty') or (uri == 'Empty')):
                page = "<HTML><HEAD><TITLE>Login Success</TITLE></HEAD><BODY><H1>Login Success</H1></BODY></HTML>"
                return(page)
            raw = urllib.parse.unquote(uri)
            if (nonce == 'a1b2c3d4e5f6'):
                target = str("https://" + host + raw)
            else:
                target = str("http://" + host + raw)
        util.redirect(req, target)
        return

    # authentication failed so re-create the list of args that
    # we can pass to the login page generator
    args = {}
    args['METHOD'] = method
    args['NONCE'] = nonce
    args['APPID'] = appid
    args['HOST'] = host
    args['URI'] = uri

    # pass the request object and post arguments to the page generator
    if (authResult == 1):
        page = _generate_page(req,captureSettings,args, _("Invalid username or password. Please try again.") )
    elif (authResult == 2):
        page = _generate_page(req,captureSettings,args, _("You are already logged in from another location.") )
    else:
        page = _generate_page(req,captureSettings,args, _("The server returned an unexpected error.") )

    # return the login page we just created
    return(page)

#-----------------------------------------------------------------------------
# Called as a POST method by infopage.html when the Continue button is clicked.
# Static arguments are the hidden fields that store the details of the page
# originally requested.  The agree field is special.  When no agree box is
# included on the page, it is configured as a hidden field with the value
# set to 'agree'.  When the agree box is enabled, it is configured as a checkbox
# which will return 'agree' if checked.  If unchecked, it will not be included
# in the POST data.  To handle this scenario, we use a function parameter
# default of 'empty' which will cause app.userActivate to return false.

def infopost(req,method=None,nonce=None,appid=None,host=None,uri=None,agree=b'empty'):
    # On Python 3.11, mod_python FieldStorage returns bytes keys which
    # don't match str parameter names in apply_fs_data, so args are empty
    if method is None or nonce is None or appid is None or host is None or uri is None:
        fields = _get_form_fields(req)
        if method is None: method = fields.get('method', '')
        if nonce is None: nonce = fields.get('nonce', '')
        if appid is None: appid = fields.get('appid', '')
        if host is None: host = fields.get('host', '')
        if uri is None: uri = fields.get('uri', '')
        if agree == b'empty': agree = fields.get('agree', 'empty')
    if type(method) == bytes:
        method = method.decode('utf-8')
    if type(nonce) == bytes:
        nonce = nonce.decode('utf-8')
    if type(appid) == bytes:
        appid = appid.decode('utf-8')
    if type(host) == bytes:
        host = host.decode('utf-8')
    if type(uri) == bytes:
        uri = uri.decode('utf-8')
    if type(agree) == bytes:
        agree = agree.decode('utf-8')

    # get the network address of the client
    address = req.get_remote_host(apache.REMOTE_NOLOOKUP,None)

    # load the app settings
    captureSettings = _load_capture_settings(req,appid)
    if not isinstance(captureSettings, dict):
        return _CAPTURE_CONFIGURATION_ERROR

    args = {}
    args['METHOD'] = method
    args['NONCE'] = nonce
    args['APPID'] = appid
    args['HOST'] = host
    args['URI'] = uri

    if agree != "agree":
        page = _generate_page(req,captureSettings,args, _("You must enable the checkbox above to continue.") )
        return page

    authentication_type = captureSettings.get("authenticationType")
    if authentication_type in list(OAUTH_PROVIDERS.keys()):
        if authentication_type == "ANY_OAUTH":
            page = _generate_page(req,captureSettings,args,"",page=None,template_name="pickpage.html")
        else:
            target = _generate_page(req,captureSettings,args,"",OAUTH_PROVIDERS[authentication_type]["uri"])
            if target == _CAPTURE_CONFIGURATION_ERROR:
                return target
            if authentication_type == "GOOGLE" and not target.startswith("https://accounts.google.com/o/oauth2/v2/auth?"):
                return target
            util.redirect(req, target)
            return
    else:
        # No authentication, just agree

        # call the app to authenticate the user
        captureApp = _load_rpc_manager(appid)
        authResult = captureApp.userActivate(address,agree)

        # on successful login redirect to the redirectUrl if not empty
        # otherwise send them to the page originally requested
        if (authResult == 0):
            redirectUrl = captureSettings.get('redirectUrl')
            if (redirectUrl != None and len(redirectUrl) != 0 and (not redirectUrl.isspace())):
                target = str(redirectUrl)
            else:
                if ((host == 'Empty') or (uri == 'Empty')):
                    page = "<HTML><HEAD><TITLE>Login Success</TITLE></HEAD><BODY><H1>Login Success</H1></BODY></HTML>"
                    return(page)
                raw = urllib.parse.unquote(uri)
                if (nonce == 'a1b2c3d4e5f6'):
                    target = str("https://" + host + raw)
                else:
                    target = str("http://" + host + raw)
            util.redirect(req, target)
            return

    # return the page we just created
    return(page)

#-----------------------------------------------------------------------------
# This function generates the actual captive portal page

def _generate_page(req,captureSettings,args,extra='',page=None,template_name=None):

    # We use the path from the request filename to locate the correct template
    # and start with the OAuth selection page if that authentication type is
    # enabled. Otherwise we use the configured page type to decide.
    if page is None:
        if template_name is None:
            if (captureSettings.get('pageType') == 'BASIC_LOGIN'):
                # name = req.filename[:req.filename.rindex('/')] + "/authpage.html"
                template_name = "authpage.html"
            elif (captureSettings.get('pageType') == 'BASIC_MESSAGE'):
                # name = req.filename[:req.filename.rindex('/')] + "/infopage.html"
                template_name = "infopage.html"
            else:
                return _CAPTURE_CONFIGURATION_ERROR

        path = req.filename[:req.filename.rindex('/')]
        template_file_name = f"{path}/{template_name}"

        webfile = open(template_file_name, "r")
        page = webfile.read();
        webfile.close()

    if (not 'certificateDetection' in captureSettings):
        captureSettings['certificateDetection'] = 'DISABLE_DETECTION'

    if captureSettings['certificateDetection'] == 'CHECK_CERTIFICATE':
        page = _replace_marker(page,'$.SecureEndpointCheck.$','checkSecureEndpoint(false);')
    elif captureSettings['certificateDetection'] == 'REQUIRE_CERTIFICATE':
        page = _replace_marker(page,'$.SecureEndpointCheck.$','checkSecureEndpoint(true);')
    else:
        page = _replace_marker(page,'$.SecureEndpointCheck.$','')


    is_google_auth = "false"
    if (captureSettings.get("authenticationType") == 'GOOGLE'):
        is_google_auth = "true"
    page = _replace_marker(page,'$.GOOGLEAUTH.$', is_google_auth)
    if (captureSettings.get('pageType') == 'BASIC_LOGIN'):
        page = _replace_marker(page,'$.CompanyName.$', captureSettings.get('companyName'))
        page = _replace_marker(page,'$.PageTitle.$', captureSettings.get('basicLoginPageTitle'))
        page = _replace_marker(page,'$.WelcomeText.$', captureSettings.get('basicLoginPageWelcome'))
        page = _replace_marker(page,'$.MessageText.$', captureSettings.get('basicLoginMessageText'))
        page = _replace_marker(page,'$.UserLabel.$', captureSettings.get('basicLoginUsername'))
        page = _replace_marker(page,'$.PassLabel.$', captureSettings.get('basicLoginPassword'))
        page = _replace_marker(page,'$.FooterText.$', captureSettings.get('basicLoginFooter'))

    if (captureSettings.get('pageType') == 'BASIC_MESSAGE'):
        page = _replace_marker(page,'$.CompanyName.$', captureSettings.get('companyName'))
        page = _replace_marker(page,'$.PageTitle.$', captureSettings.get('basicMessagePageTitle'))
        page = _replace_marker(page,'$.WelcomeText.$', captureSettings.get('basicMessagePageWelcome'))
        page = _replace_marker(page,'$.MessageText.$', captureSettings.get('basicMessageMessageText'))
        page = _replace_marker(page,'$.FooterText.$', captureSettings.get('basicMessageFooter'))

        if (captureSettings.get('basicMessageAgreeBox') == True):
            page = _replace_marker(page,'$.AgreeText.$', captureSettings.get('basicMessageAgreeText'))
            page = _replace_marker(page,'$.AgreeBox.$','checkbox')
        else:
            page = _replace_marker(page,'$.AgreeText.$', '')
            page = _replace_marker(page,'$.AgreeBox.$','hidden')

    google_template = OAUTH_PROVIDERS["GOOGLE"]["uri"]
    google_redirect = page == google_template
    provider_picker = template_name == "pickpage.html"
    if google_redirect or provider_picker or page == OAUTH_PROVIDERS["MICROSOFT"]["uri"]:
        try:
            uvmContext = Uvm().getUvmContext()
            networkSettings = uvmContext.networkManager().getNetworkSettings()
            relay_uri = uvmContext.uriManager().getUri("https://auth-relay.edge.arista.com/callback.php")
        except Exception:
            networkSettings = relay_uri = None
        if not isinstance(networkSettings, dict) or not isinstance(relay_uri, str) or not relay_uri.strip():
            req.log_error("handler.py: Captive Portal OAuth redirect configuration is unavailable.")
            return _CAPTURE_CONFIGURATION_ERROR

        port = None

        if (captureSettings.get("alwaysUseSecureCapture" == True)):
            schema = "https://"
            if (networkSettings.get('httpsPort') != 443):
                port = networkSettings.get('httpsPort')
        else:
            schema = "http://"
            if (networkSettings.get('httpPort') != 80):
                port = networkSettings.get('httpPort')

        if port is not None:
            port = f":{port}"
        else:
            port = ""

        target = f"{schema}{req.hostname}{port}/capture/handler.py/index?nonce={args['NONCE']}&method={args['METHOD']}&appid={args['APPID']}&host={args['HOST']}&uri={args['URI']}"

        if google_redirect or provider_picker:
            try:
                google_config = _get_google_oauth_config(_load_rpc_manager(args['APPID'], uvmContext))
                custom_google = google_config["credentialMode"] == "CUSTOM"
                client_id = google_config["clientId"] if custom_google else OAUTH_PROVIDERS["GOOGLE"]["platform"]
                google_uri = google_template.replace('$.GoogleClientId.$', urllib.parse.quote(client_id, safe=''))
                google_uri = google_uri.replace('$.GoogleState.$', urllib.parse.quote(target + "&authmode=GOOGLE"))
                google_relay_uri = urllib.parse.quote(relay_uri, safe='') if custom_google else relay_uri
                google_uri = google_uri.replace('$.AuthRelayUri.$', google_relay_uri)
            except Exception:
                if google_redirect:
                    return _google_oauth_failure(req)
                req.log_error("handler.py: Google authentication is temporarily unavailable.")
                google_link = 'aria-disabled="true"'
                google_text = "Google login is temporarily unavailable."
            else:
                if google_redirect:
                    return google_uri
                google_link = 'href="' + _html_escape(google_uri) + '"'
                google_text = "Login with Google account"
            page = _replace_marker(page, '$.GoogleAuthLink.$', google_link)
            page = _replace_marker(page, '$.GoogleAuthText.$', google_text)

        page = _replace_marker(page,'$.MicrosoftState.$', urllib.parse.quote(target + "&authmode=MICROSOFT"))

        page = _replace_marker(page,'$.AuthRelayUri.$', relay_uri)

    # plug the values into the hidden form fields of the authentication page
    # page by doing  search and replace for each of the placeholder text tags.
    # These values originate from end-user form/query input and are HTML-escaped
    # to prevent reflected XSS into attribute contexts (UNT-02).
    page = _replace_marker(page,'$.method.$', _html_escape(args['METHOD']))
    page = _replace_marker(page,'$.nonce.$', _html_escape(args['NONCE']))
    page = _replace_marker(page,'$.appid.$', _html_escape(args['APPID']))
    page = _replace_marker(page,'$.host.$', _html_escape(args['HOST']))
    page = _replace_marker(page,'$.uri.$', _html_escape(args['URI']))

    # replace the text in the problem section with the agumented value
    page = _replace_marker(page,'$.ProblemText.$', _html_escape(extra))

    # debug = create_debug(args,captureSettings)
    debug = ""
    page = _replace_marker(page,'<!--DEBUG-->',debug)

    # return the login page we just created
    return(page)

#-----------------------------------------------------------------------------
def _get_google_oauth_config(capture_app):

    config = capture_app.getGoogleOAuthConfig()
    if isinstance(config, dict) and "map" in config and not config.keys() - {"map", "javaClass"}:
        config = config["map"]
    if (not isinstance(config, dict) or config.keys() - {"credentialMode", "clientId"}
            or config.get("credentialMode") not in ("DEFAULT", "CUSTOM")):
        raise ValueError("Invalid Google OAuth credential mode")
    if config["credentialMode"] == "CUSTOM":
        client_id = config.get("clientId")
        if not isinstance(client_id, str) or not client_id.strip() or len(client_id) > 1024:
            raise ValueError("Invalid Google OAuth client ID")
    return config


def _google_oauth_failure(req, reason=None):

    req.log_error("handler.py: Google authentication could not be completed.")
    message = "Google login could not be completed"
    if isinstance(reason, str) and reason:
        message += f": {reason}"
    return _LOGIN_FAILURE_PAGE.format(_html_escape(message + ". Please try again or contact your administrator."))

#-----------------------------------------------------------------------------
# Pulls page arguments out of a URI and stores them in a list.

def _split_args(args):

    canon_args = {}                     # Start an empty list
    if args == None:                    # Return the empty list if no args
        return(canon_args)

    arglist = args.split('&')           # Split into list of name=value strings

    for arg in arglist:                 # Now split each name=value and
        tmp = arg.split('=')            # turn them into sub-lists
        if len(tmp) == 1:               # with name in the first part
            canon_args[tmp[0]] = None   # and value in the second part
        else:
            canon_args[tmp[0].upper()] = tmp[1]
    return(canon_args)

#-----------------------------------------------------------------------------
# loads and returns the app RPC object needed for the authentication calls

def _load_rpc_manager(appid=None, uvmContext=None):

    # first we get the uvm context
    if uvmContext is None:
        uvmContext = Uvm().getUvmContext()

    # if no appid provided we lookup capture app by name
    # otherwise we use the appid passed to us
    if (appid == None):
        captureApp = uvmContext.appManager().app("captive-portal")
    else:
        captureApp = uvmContext.appManager().app(int(appid))

    # if we can't find the app then throw an exception
    if (captureApp == None):
        raise Exception("The uvm app manager could not locate captive-portal")

    return(captureApp)

#-----------------------------------------------------------------------------
# loads the app settings

def _load_capture_settings(req,appid=None):

    captureSettings = None

    # start with our company name
    companyName = 'Arista'

    # if there is an OEM name configured we use that instead of our company name
    oemName = settings_reader.get_settings_item("/usr/share/untangle/conf/oem.js","oemName")
    if (oemName != None):
        companyName = oemName

    # if there is a company name in the branding manager it wins over everything else
    brandco = settings_reader.get_app_settings_item('branding-manager','companyName')
    if (brandco != None):
        companyName = brandco

    try:
        if (appid == None):
            captureSettings = settings_reader.get_app_settings('captive-portal')
        else:
            captureSettings = settings_reader.get_appid_settings(int(appid))
    except Exception as e:
        req.log_error("handler.py: Exception loading settings: %s" % str(e))

    if not isinstance(captureSettings, dict):
        req.log_error("handler.py: Unable to load capture settings for appid: %s" % str(appid))
        return None
    if (captureSettings.get('pageType') == None):
        req.log_error("handler.py: Missing required setting: pageType")
        return None

    # Old installations can still have a saved CUSTOM page type. Treat it as
    # the built-in message page so no legacy custom content is loaded.
    # Remove this if block in 18.0 or future releases.
    if (captureSettings.get('pageType') == 'CUSTOM'):
        req.log_error("handler.py: Legacy CUSTOM page type; using BASIC_MESSAGE")
        captureSettings['pageType'] = 'BASIC_MESSAGE'

    # add the company name to the app settings dictionary
    captureSettings['companyName'] = companyName

    # add some headers to prevent caching any of our stuff
    req.headers_out.add("Cache-Control", "no-store, no-cache, must-revalidate, post-check=0, pre-check=0")
    req.headers_out.add("Pragma", "no-cache")
    req.headers_out.add("Expires", "Mon, 10 Jan 2000 00:00:00 GMT")
    req.headers_out.add("Connection", "close")

    return(captureSettings)

#-----------------------------------------------------------------------------
# builds a string of debug info

def create_debug(args,captureSettings):

    debug = "<BR><HR><BR>";
    debug += "<BR>===== ARGUMENTS =====<BR>\r\n"
    debug += pprint.pformat(args)
    debug += "<BR>===== CAPTURE SETTINGS =====<BR>\r\n"
    debug += pprint.pformat(captureSettings)
    return(debug)

#-----------------------------------------------------------------------------
# generates a simply reply object that the extjs script uses to determine
# the status of a custom upload form post request

def extjs_reply(status,message,filename=""):

    if (status == True):
        result = "{success:true,msg:\"%s\",filename:\"%s\"}" % (message,filename)
    else:
        result = "{success:false,msg:\"%s\",filename:\"%s\"}" % (message,filename)

    return(result)

#-----------------------------------------------------------------------------
# Extract form fields from req.form, handling bytes keys from Python 3.11

def _get_form_fields(req):
    fields = {}
    form = getattr(req, 'form', None)
    if form is not None and hasattr(form, 'list') and form.list:
        for field in form.list:
            name = field.name
            value = field.value
            if type(name) == bytes:
                name = name.decode('utf-8')
            if type(value) == bytes:
                value = value.decode('utf-8')
            fields[name] = value
    return fields

#-----------------------------------------------------------------------------
# forces stuff loaded from settings files to be UTF-8 when plugged
# into the page template files

def _replace_marker(page,marker,output):

    if type(marker) == bytes:
        marker = marker.decode("utf-8")
    if type(output) == bytes:
        output = output.decode("utf-8")

    page = page.replace(marker,output)

    return(page)

#-----------------------------------------------------------------------------
# HTML-escapes a value for safe substitution into HTML attribute / text contexts.
# Tolerates bytes input - the i18n _() helper uses lgettext() which returns
# bytes on Python < 3.11, matching the existing _replace_marker contract.

def _html_escape(value):

    if value is None:
        return ''
    if type(value) == bytes:
        value = value.decode("utf-8")
    return html.escape(value, quote=True)
