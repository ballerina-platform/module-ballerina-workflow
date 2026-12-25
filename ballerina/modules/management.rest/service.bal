// Copyright (c) 2026, WSO2 LLC. (https://www.wso2.com).
//
// WSO2 LLC. licenses this file to you under the Apache License,
// Version 2.0 (the "License"); you may not use this file except
// in compliance with the License.
// You may obtain a copy of the License at
//
//    http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied. See the License for the
// specific language governing permissions and limitations
// under the License.

import ballerina/auth;
import ballerina/http;
import ballerina/jwt;
import ballerina/lang.runtime;
import ballerina/log;
import ballerina/workflow.management;

// All configurable variables are scoped to [ballerina.workflow.management.rest] in Config.toml.
//
// Importing this module serves the API; `enableManagementApi = false` turns it off.
//
// K8s-internal (no auth, no TLS):
//   [ballerina.workflow.management.rest]
//   enableBasicAuth = false
//
// Externally-exposed (Basic Auth + TLS):
//   [ballerina.workflow.management.rest]
//   enableTls = true
//   certFile  = "/etc/certs/tls.crt"
//   keyFile   = "/etc/certs/tls.key"
//
//   [[ballerina.auth.users]]
//   username = "ops"
//   password = "s3cret!"
//
// Every resource below is a thin HTTP adapter over `management:executeCommand`:
// it maps the route to the operation name, packs the query/path/body parameters, carries
// the caller identity from the x-user-* headers, and relays the {httpStatus, body} result.
// One execution path serves HTTP and command callers alike, so the two can never drift.

// Validates the management API configuration so any misconfiguration causes a
// descriptive error at startup rather than a silent runtime failure, and then starts
// the management HTTP service programmatically unless enableManagementApi = false.
// When the API is disabled, no listener is created and no port is reserved —
// importing `ballerina/workflow.management` alone never opens a port, and importing
// this module with the API disabled doesn't either.
//
// Module init order guarantees `workflow.management` (this module's dependency)
// initializes first, so every resource below can delegate to it safely.
#
# + return - An error if the management service cannot be started
function init() returns error? {
    validateManagementApiConfig();
    check startManagementService();
}

# Master switch for the management HTTP API. Importing this module serves the API
# (the default, `true`); set `false` to keep the import without opening the port.
# `ballerina/workflow.management` alone never opens a port. Workflow execution runs
# independently of this flag.
public configurable boolean enableManagementApi = true;

# TCP port the management service listens on.
# Default is 8234.
public configurable int port = 8234;

# Enables HTTPS on the listener.
# Suitable for external deployments; leave `false` for K8s-internal services
# where TLS termination is handled by the ingress controller.
# When `true`, both `certFile` and `keyFile` must be non-empty or the program
# panics at startup with a descriptive error.
configurable boolean enableTls = false;

# Path to the PEM-encoded TLS certificate file.
# Required when `enableTls = true`.
configurable string certFile = "";

# Path to the PEM-encoded TLS private key file.
# Required when `enableTls = true`.
configurable string keyFile = "";

# Enables CORS headers on the listener.
# Set to `false` if CORS is handled upstream (e.g. by an API gateway).
configurable boolean enableCors = true;

# Allowed CORS origins.
# Defaults to `["*"]` (allow all origins). Restrict to specific origins
# in production, e.g. `["https://portal.example.com"]`.
configurable string[] corsAllowOrigins = ["*"];

# Allowed HTTP methods for CORS requests.
# Defaults to all standard REST methods.
configurable string[] corsAllowMethods = ["GET", "POST", "PUT", "DELETE", "OPTIONS"];

# Allowed request headers for CORS requests.
# Defaults to common headers used by the management API.
# If you customize `apiKeyHeader` or `jwtAuthHeader`, ensure it's included in this list.
configurable string[] corsAllowHeaders = ["Content-Type", "x-user-id", "x-user-roles", "Authorization", "x-api-key"];

# Whether to allow credentials (cookies, authorization headers) in CORS requests.
# Set to `true` if your frontend needs to send credentials.
configurable boolean corsAllowCredentials = false;

# Maximum age (in seconds) for caching CORS preflight responses.
# Defaults to ~24 hours (84900 seconds).
configurable decimal corsMaxAge = 84900;

# Enables HTTP Basic Authentication via Ballerina's built-in file user store, with credentials
# from `[[ballerina.auth.users]]` in Config.toml. Defaults to `true` so enabling the management
# API without auth is caught at startup rather than silently exposing an endpoint.
#
# The caller's user ID is the authenticated username, with no roles. When a trusted service,
# such as a gateway, authenticates with basic auth and forwards the end user's identity in the
# `x-user-id` and `x-user-roles` headers, set `trustForwardedIdentity = true` to read them.
# To give each user their own roles, use `enableJwtAuth`, or `enableOAuth` with JWT access tokens.
configurable boolean enableBasicAuth = true;

# Enables JWT Bearer token authentication (`Authorization: Bearer <token>` by default).
# Tokens are validated against the JWKS endpoint specified by `jwksUrl`.
# When `true`, `jwksUrl` must be non-empty or the program panics at startup;
# `jwtIssuer` and `jwtAudience` are optional. The token is read from `jwtAuthHeader`.
configurable boolean enableJwtAuth = false;

# Name of the HTTP header that carries the JWT. Defaults to the standard
# `Authorization` header, where the token is expected as `Bearer <token>`.
# Set it (e.g. `X-JWT-Assertion`) when a gateway in front of the runtime keeps
# `Authorization` for its own credential and forwards the caller's JWT in another
# header; that header may carry the bare token or `Bearer <token>`. Header names
# are case-insensitive. Add a custom header to `corsAllowHeaders` for browser clients.
#
# Enabled schemes are alternatives: a request passes with any one valid credential,
# and a presented credential that fails is refused.
configurable string jwtAuthHeader = AUTHORIZATION_HEADER;

// The configured JWT header, trimmed once so lookups match what the client sends.
final string jwtHeaderName = jwtAuthHeader.trim();

# Expected issuer (`iss`) claim value for JWT validation.
# Optional: when unset or blank, the `iss` claim is not checked.
configurable string? jwtIssuer = ();

# Expected audience (`aud`) claim value for JWT validation.
# Optional: when unset or blank, the `aud` claim is not checked.
configurable string? jwtAudience = ();

# JWKS endpoint URL used to fetch public keys for JWT signature verification.
# Required when `enableJwtAuth = true`.
configurable string jwksUrl = "";

# Enables OAuth2 Bearer token authentication via token introspection.
# When `true`, `oauth2IntrospectionUrl` must be non-empty or the program
# panics at startup.
configurable boolean enableOAuth = false;

# OAuth2 token introspection endpoint URL.
# Required when `enableOAuth = true`.
configurable string oauth2IntrospectionUrl = "";

# Enables API key authentication via a custom request header.
# When `true`, `apiKeyValue` must be non-empty or the program panics at startup.
# An API key carries no user: the caller has no user ID or roles unless
# `trustForwardedIdentity = true`, which reads them from the `x-user-id` and `x-user-roles` headers.
configurable boolean enableApiKey = false;

# Name of the HTTP header that carries the API key.
# Defaults to `x-api-key`.
configurable string apiKeyHeader = "x-api-key";

# Expected API key value.
# Required when `enableApiKey = true`.
configurable string apiKeyValue = "";

# Validates the management API configuration at module startup.
# Called from this module's `init()`.
# When `enableManagementApi = true`, every enabled auth and TLS option is
# checked; if its required parameters are empty the program panics with a
# descriptive message so that the misconfiguration is caught immediately
# rather than causing a silent security vulnerability at runtime.
isolated function validateManagementApiConfig() {
    if !enableManagementApi {
        return; // Nothing to validate when the API is disabled
    }

    if enableTls {
        if certFile == "" || keyFile == "" {
            panic error("workflow.management.rest: TLS is enabled (enableTls = true) " +
                "but 'certFile' and/or 'keyFile' are not configured. " +
                "Set both paths or disable TLS with enableTls = false.");
        }
    }

    if enableJwtAuth {
        error? jwtError = jwtConfigError(jwksUrl, jwtAuthHeader);
        if jwtError is error {
            panic jwtError;
        }
    }

    if enableOAuth {
        if oauth2IntrospectionUrl == "" {
            panic error("workflow.management.rest: OAuth2 auth is enabled (enableOAuth = true) " +
                "but 'oauth2IntrospectionUrl' is not set.");
        }
    }

    if enableApiKey {
        if apiKeyValue == "" {
            panic error("workflow.management.rest: API key auth is enabled (enableApiKey = true) " +
                "but 'apiKeyValue' is not set.");
        }
    }

    if enforceScopes && !enableJwtAuth && !enableOAuth {
        panic error("workflow.management.rest: scope enforcement is enabled (enforceScopes = true) " +
            "but no token-based auth is: enable 'enableJwtAuth' or 'enableOAuth', " +
            "or disable scope enforcement.");
    }
}

# Names the authentication in force, so the startup log makes an unprotected endpoint
# obvious rather than leaving it to be discovered.
#
# + return - A short description of the enabled schemes
isolated function describeManagementAuth() returns string {
    string[] schemes = [];
    if enableJwtAuth {
        schemes.push("JWT");
    }
    if enableOAuth {
        schemes.push("OAuth2");
    }
    if enableBasicAuth {
        schemes.push("basic");
    }
    if enableApiKey {
        schemes.push("API key");
    }
    if schemes.length() == 0 {
        return "none — the API is open to anyone who can reach the port";
    }
    return string:'join(", ", ...schemes);
}

# Describes where the caller's user ID and roles come from, for the startup log line.
#
# + return - The identity source under the configured schemes
isolated function describeIdentitySource() returns string {
    boolean authEnabled = enableJwtAuth || enableOAuth || enableBasicAuth || enableApiKey;
    if trustForwardedIdentity || !authEnabled {
        return "x-user-id and x-user-roles headers";
    }
    return "verified credential only";
}

# Builds the `http:ListenerConfiguration` from the configurable variables.
# Wires TLS only — CORS is configured at service level via `@http:ServiceConfig`.
# + return - Listener configuration with TLS wired when `enableTls` is true.
isolated function buildMgmtListenerConfig() returns http:ListenerConfiguration {
    http:ListenerConfiguration cfg = {host: "0.0.0.0"};
    if enableTls && certFile != "" && keyFile != "" {
        cfg.secureSocket = {
            key: {certFile: certFile, keyFile: keyFile}
        };
    }
    return cfg;
}

// Deliberately a plain module-level variable, NOT a `listener` declaration.
// A `listener` declaration would put the listener under the runtime's module-listener
// lifecycle in addition to the dynamic registration performed below, effectively
// registering the service twice — and it would always reserve the port. This module
// owns the full lifecycle instead: the listener exists only while the management API
// is enabled (create + attach + start + dynamic registration in
// startManagementService(), deregistration + graceful stop in stopManagementService()).
http:Listener? mgmtListener = ();

# Creates the management listener, attaches the service, and starts it — only when
# `enableManagementApi = true`. Called from the module's init function. When the API is
# disabled this is a no-op: no listener is created and the port stays free, so a
# program that imports this module purely for its programmatic helpers opens no
# port. The started listener is registered as a dynamic listener with the runtime,
# which keeps a `main`-function program alive after `main` returns so the
# management API stays available.
#
# + return - An error if creating, attaching, or starting the listener fails
function startManagementService() returns error? {
    if !enableManagementApi {
        log:printDebug("Workflow management REST API is disabled; no port is reserved");
        return;
    }
    check startManagementListener();
}

# Creates, attaches, starts, and registers the management listener — the lifecycle that
# `startManagementService` gates behind `enableManagementApi`. Factored out so the
# module's tests can exercise the lifecycle directly while the test configuration keeps
# the API disabled (no port reserved at module init).
#
# + return - An error if creating, attaching, or starting the listener fails
function startManagementListener() returns error? {
    http:Listener httpListener = check new (port, buildMgmtListenerConfig());
    mgmtListener = httpListener;
    check httpListener.attach(mgmtService, "/workflow");
    check httpListener.'start();
    // Say so plainly: this is an inbound surface on a port, and it is what keeps a
    // workflow integration running once `main` returns.
    log:printInfo(string `Workflow management REST API enabled on ` +
            string `${enableTls ? "https" : "http"}://localhost:${port}/workflow` +
            string ` (auth: ${describeManagementAuth()}; caller identity: ${describeIdentitySource()})`);
    if basicAuthUsersMissing {
        log:printWarn("Workflow management REST API: basic auth is enabled but no users are configured, " +
                "so every request is refused with 401. " + BASIC_AUTH_USERS_HINT);
    }
    // Always stop the listener on shutdown. With a programmatically started listener the
    // runtime no longer does this automatically (it only manages `listener` declarations);
    // an un-stopped listener would hold the port past program end (e.g. across `bal test`
    // module executions).
    runtime:onGracefulStop(stopManagementService);
    runtime:registerListener(httpListener);
}

# Deregisters the management listener from the runtime and stops it gracefully so that
# shutdown is not blocked and the port is released. A no-op when the management API is
# disabled (no listener was created).
#
# + return - An error if stopping the listener fails
function stopManagementService() returns error? {
    http:Listener? httpListener = mgmtListener;
    if httpListener is () {
        return;
    }
    // Clear the reference first so a second invocation (e.g. the graceful-stop handler
    // firing after a test already stopped the listener) is a clean no-op.
    mgmtListener = ();
    runtime:deregisterListener(httpListener);
    check httpListener.gracefulStop();
}

// ── Authentication ───────────────────────────────────────────────────────────────
// Every scheme is enforced by ManagementGatewayInterceptor with Ballerina's listener
// handler classes. `@http:ServiceConfig { auth }` cannot be used: the compiler wires it
// in only for service declarations, and `mgmtService` is a service value attached at
// runtime, so the annotation would be silently ignored.
//
// BasicAuth  → ListenerFileUserStoreBasicAuthHandler (credentials from [[ballerina.auth.users]])
// JWT        → ListenerJwtAuthHandler (validated against the JWKS endpoint), on `jwtAuthHeader`
// OAuth2     → ListenerOAuth2Handler (token introspection), on `Authorization`
// API key    → compared against `apiKeyValue`
//
// OR logic: a request passes if it satisfies any ONE of the enabled schemes.
// With none enabled no auth is required — suitable for K8s-internal deployments
// where the service mesh handles identity.

# Builds the `http:CorsConfig` from the configurable CORS variables.
# Called once at module initialization via `@http:ServiceConfig`.
# + return - The CORS configuration; origins are empty when CORS is disabled.
isolated function buildCorsConfig() returns http:CorsConfig {
    if !enableCors {
        return {allowOrigins: []};
    }
    return {
        allowOrigins: corsAllowOrigins,
        allowHeaders: corsAllowHeaders,
        allowMethods: corsAllowMethods,
        allowCredentials: corsAllowCredentials,
        maxAge: corsMaxAge
    };
}

# Checks the JWT configurables that must be set when `enableJwtAuth = true`.
#
# + url - `jwksUrl`
# + authHeader - `jwtAuthHeader`
# + return - An error naming the missing setting, or `()` when the configuration is usable
isolated function jwtConfigError(string url, string authHeader) returns error? {
    // Without a JWKS URL no signature is verified, so any well-formed token would pass.
    if url == "" {
        return error("workflow.management.rest: JWT auth is enabled (enableJwtAuth = true) " +
            "but 'jwksUrl' is not set.");
    }
    if authHeader.trim() == "" {
        return error("workflow.management.rest: JWT auth is enabled (enableJwtAuth = true) " +
            "but 'jwtAuthHeader' is blank. Set a header name or leave it at its default.");
    }
    return;
}

isolated function jwtValidatorConfig() returns http:JwtValidatorConfig =>
    jwtValidatorConfigOf(jwksUrl, jwtIssuer, jwtAudience);

# Builds the JWT validator configuration; an unset or blank claim is left out so it is not checked.
#
# + url - `jwksUrl`
# + issuer - `jwtIssuer`
# + audience - `jwtAudience`
# + return - The validator configuration
isolated function jwtValidatorConfigOf(string url, string? issuer, string? audience) returns http:JwtValidatorConfig {
    http:JwtValidatorConfig config = {signatureConfig: {jwksConfig: {url}}};
    if issuer is string && issuer.trim() != "" {
        config.issuer = issuer;
    }
    if audience is string && audience.trim() != "" {
        config.audience = audience;
    }
    return config;
}

# Whether a header name is the standard `Authorization` header (names are case-insensitive).
#
# + name - The configured header name
# + return - `true` when the name is `Authorization` in any case
isolated function usesAuthorizationHeader(string name) returns boolean =>
    name.trim().toLowerAscii() == AUTHORIZATION_HEADER.toLowerAscii();

# Whether a bearer token in `Authorization` is validated by the gateway, and so may be read for identity.
#
# + jwtAuth - `enableJwtAuth`
# + jwtHeader - `jwtAuthHeader`, trimmed
# + oauth - `enableOAuth`
# + return - `true` when JWT auth reads `Authorization` or OAuth2 is on
isolated function authorizationBearerValidated(boolean jwtAuth, string jwtHeader, boolean oauth) returns boolean =>
    (jwtAuth && usesAuthorizationHeader(jwtHeader)) || oauth;

// A handler is built only when its scheme is on and configured; a missing setting panics in init() instead.
final http:ListenerJwtAuthHandler? jwtAuthHandler =
    enableJwtAuth && jwksUrl != "" ? new (jwtValidatorConfig()) : ();

final http:ListenerFileUserStoreBasicAuthHandler? basicAuthHandler = enableBasicAuth ? new ({}) : ();

// Basic auth is the only scheme on and its user store is empty, so no request can be admitted.
final boolean basicAuthUsersMissing =
    isBasicAuthTheOnlyScheme(enableBasicAuth, enableJwtAuth, enableOAuth, enableApiKey) && isFileUserStoreEmpty();

# Whether basic auth is enabled and no other scheme is, so an empty user store refuses every request.
#
# + basicAuth - `enableBasicAuth`
# + jwtAuth - `enableJwtAuth`
# + oauth - `enableOAuth`
# + apiKey - `enableApiKey`
# + return - `true` when basic auth is the only enabled scheme
isolated function isBasicAuthTheOnlyScheme(boolean basicAuth, boolean jwtAuth, boolean oauth, boolean apiKey)
        returns boolean => basicAuth && !jwtAuth && !oauth && !apiKey;

const string BASIC_AUTH_USERS_HINT = "Add users under [[ballerina.auth.users]] in Config.toml, or set " +
    "enableBasicAuth = false under [ballerina.workflow.management.rest] for local development.";

// A credential no real user holds, used only to ask the file user store whether it has users.
const string USER_STORE_PROBE = "d29ya2Zsb3ctdXNlci1zdG9yZS1wcm9iZTo="; // workflow-user-store-probe:

# Whether `[[ballerina.auth.users]]` holds no users. The store has no listing API, so this reads
# the error it answers a probe credential with when it is empty.
#
# + return - `true` when the file user store is not configured
isolated function isFileUserStoreEmpty() returns boolean {
    auth:ListenerFileUserStoreBasicAuthProvider provider = new ({});
    auth:UserDetails|auth:Error result = provider.authenticate(USER_STORE_PROBE);
    return result is auth:Error && result.message().includes("not provided");
}

final http:ListenerOAuth2Handler? oauth2AuthHandler = enableOAuth && oauth2IntrospectionUrl != ""
    ? new ({url: oauth2IntrospectionUrl}) : ();

# What the gateway interceptor admits a request with. Built from the module's
# configurables by `defaultGatewayConfig`; tests construct it directly.
#
# + identity - The identity-resolution configuration
# + jwtHeader - The header carrying the JWT; only read when `jwtHandler` is set
# + jwtHandler - Validates the JWT; `()` when JWT auth is off
# + basicAuthHandler - Validates basic auth; `()` when basic auth is off
# + basicAuthUsersMissing - Basic auth is the only scheme on and no users are configured; the refusal says
#                           how to fix it
# + oauth2Handler - Introspects an OAuth2 bearer token in `Authorization`; `()` when OAuth2 is off
# + apiKeyEnabled - Whether API key auth is enabled
# + apiKeyHeader - The header carrying the API key
# + apiKeyValue - The expected API key
type GatewayConfig record {|
    CallerIdentityConfig identity;
    string jwtHeader;
    http:ListenerJwtAuthHandler? jwtHandler;
    http:ListenerFileUserStoreBasicAuthHandler? basicAuthHandler;
    boolean basicAuthUsersMissing = false;
    http:ListenerOAuth2Handler? oauth2Handler;
    boolean apiKeyEnabled;
    string apiKeyHeader;
    string apiKeyValue;
|};

isolated function defaultGatewayConfig() returns GatewayConfig => {
    identity: defaultIdentityConfig(),
    jwtHeader: jwtHeaderName,
    jwtHandler: jwtAuthHandler,
    basicAuthHandler,
    basicAuthUsersMissing,
    oauth2Handler: oauth2AuthHandler,
    apiKeyEnabled: enableApiKey,
    apiKeyHeader,
    apiKeyValue
};

# Admits or refuses a request on behalf of the gateway interceptor, which is the only
# place authentication is enforced: validates every credential the request presents
# for an enabled scheme, then resolves the caller identity. A presented credential that
# fails is refused outright — letting another scheme admit the request would let it run
# under an unverified identity — and a request with no valid credential is refused
# whenever any scheme is enabled.
#
# + req - The request
# + firstSegment - The first path segment under the service base path
# + cfg - The gateway configuration
# + return - The identity to store in the request context, or the response refusing the request
isolated function gateRequest(http:Request req, string firstSegment, GatewayConfig cfg)
        returns CallerIdentity|http:Unauthorized|http:Forbidden {
    boolean jwtOnAuthorization = usesAuthorizationHeader(cfg.jwtHeader);
    string? authorization = headerOf(req, AUTHORIZATION_HEADER);
    jwt:Payload? verifiedToken = ();
    boolean admitted = false;

    http:ListenerJwtAuthHandler? jwtHandler = cfg.jwtHandler;
    http:ListenerOAuth2Handler? oauth2Handler = cfg.oauth2Handler;
    if jwtHandler is http:ListenerJwtAuthHandler {
        string? value = headerOf(req, cfg.jwtHeader);
        // On `Authorization` a basic credential belongs to basic auth, not to the JWT.
        if value is string && !(jwtOnAuthorization && isBasicCredential(value)) {
            jwt:Payload|http:Unauthorized validated = validateJwt(value, cfg.jwtHeader, jwtHandler,
                    !jwtOnAuthorization);
            if validated is jwt:Payload {
                verifiedToken = validated;
                admitted = true;
            } else if !(jwtOnAuthorization && oauth2Handler is http:ListenerOAuth2Handler) {
                return <http:Unauthorized>validated;
            }
            // Otherwise the bearer may be an opaque OAuth2 token: introspection decides below.
        }
    }

    http:ListenerFileUserStoreBasicAuthHandler? basicHandler = cfg.basicAuthHandler;
    if basicHandler is http:ListenerFileUserStoreBasicAuthHandler && authorization is string
            && isBasicCredential(authorization) {
        if basicHandler.authenticate(authorization.trim()) is http:Unauthorized {
            return <http:Unauthorized>{
                headers: {"WWW-Authenticate": string `Basic realm="workflow"`},
                body: errorBody("Unauthorized: invalid basic auth credentials")
            };
        }
        admitted = true;
    }

    boolean jwtTookAuthorization = jwtOnAuthorization && verifiedToken is jwt:Payload;
    if oauth2Handler is http:ListenerOAuth2Handler && authorization is string
            && !isBasicCredential(authorization) && !jwtTookAuthorization {
        string? token = tokenOfHeaderValue(authorization, false);
        if token is () {
            return unauthorizedBearer(AUTHORIZATION_HEADER, "malformed");
        }
        var introspected = oauth2Handler->authorize(BEARER_PREFIX + token);
        if introspected is http:Unauthorized|http:Forbidden {
            return unauthorizedBearer(AUTHORIZATION_HEADER, "invalid");
        }
        admitted = true;
    }

    if cfg.apiKeyEnabled {
        string? key = headerOf(req, cfg.apiKeyHeader);
        if key is string {
            if key != cfg.apiKeyValue {
                return unauthorizedApiKey(cfg.apiKeyHeader);
            }
            admitted = true;
        }
    }

    if !admitted {
        http:Unauthorized? missing = missingCredential(cfg);
        if missing is http:Unauthorized {
            return missing;
        }
    }
    return resolveCallerIdentity(req, firstSegment, cfg.identity, verifiedToken);
}

# The refusal for a request that presents no credential, naming what would be accepted.
#
# + cfg - The gateway configuration
# + return - The `401`, or `()` when no scheme is enabled and the API is open
isolated function missingCredential(GatewayConfig cfg) returns http:Unauthorized? {
    string[] accepted = [];
    string[] challenges = [];
    string hint = "";
    if cfg.jwtHandler is http:ListenerJwtAuthHandler {
        accepted.push(string `a JWT in the '${cfg.jwtHeader}' header`);
        challenges.push(string `Bearer realm="workflow"`);
    }
    if cfg.oauth2Handler is http:ListenerOAuth2Handler {
        accepted.push(string `an OAuth2 bearer token in the '${AUTHORIZATION_HEADER}' header`);
        challenges.push(string `Bearer realm="workflow"`);
    }
    if cfg.basicAuthHandler is http:ListenerFileUserStoreBasicAuthHandler {
        accepted.push("basic auth credentials");
        if cfg.basicAuthUsersMissing {
            hint = " No basic auth users are configured. " + BASIC_AUTH_USERS_HINT;
        }
        challenges.push(string `Basic realm="workflow"`);
    }
    if cfg.apiKeyEnabled {
        accepted.push(string `an API key in the '${cfg.apiKeyHeader}' header`);
        challenges.push(string `ApiKey header="${cfg.apiKeyHeader}"`);
    }
    if accepted.length() == 0 {
        return ();
    }
    return {
        headers: {"WWW-Authenticate": challenges[0]},
        body: errorBody(string `Unauthorized: credentials required (${string:'join(", or ", ...accepted)}).${hint}`)
    };
}

# Validates the JWT a request carries in `jwtAuthHeader`.
#
# + value - The header's value: `Bearer <token>`, or the bare token when `allowBare` is set
# + jwtHeader - The header's name, for the refusal message
# + handler - The JWT handler built from the module's validator configuration
# + allowBare - Whether a value with no scheme prefix is the token (custom headers only)
# + return - The validated payload, else the `401` to answer with
isolated function validateJwt(string value, string jwtHeader, http:ListenerJwtAuthHandler handler,
        boolean allowBare) returns jwt:Payload|http:Unauthorized {
    string? token = tokenOfHeaderValue(value, allowBare);
    if token is () {
        return unauthorizedBearer(jwtHeader, "malformed");
    }
    jwt:Payload|http:Unauthorized validated = handler.authenticate(BEARER_PREFIX + token);
    return validated is jwt:Payload ? validated : unauthorizedBearer(jwtHeader, "invalid");
}

isolated function unauthorizedBearer(string header, string reason) returns http:Unauthorized => {
    headers: {"WWW-Authenticate": string `Bearer realm="workflow"`},
    body: errorBody(string `Unauthorized: a valid token is required in the '${header}' header (${reason})`)
};

isolated function unauthorizedApiKey(string header) returns http:Unauthorized => {
    headers: {"WWW-Authenticate": string `ApiKey header="${header}"`},
    body: errorBody("Unauthorized: valid API key required")
};

isolated function isBasicCredential(string value) returns boolean => value.trim().startsWith(BASIC_PREFIX);

isolated function headerOf(http:Request req, string name) returns string? {
    string|http:HeaderNotFoundError value = req.getHeader(name);
    return value is string ? value : ();
}

const string CORS_REQUEST_METHOD_HEADER = "Access-Control-Request-Method";

# Whether a request is a CORS preflight. No management resource handles `OPTIONS`, so passing
# one through runs no resource: the listener answers it from the CORS configuration.
#
# + req - The request
# + return - `true` for an `OPTIONS` request carrying `Access-Control-Request-Method`
isolated function isCorsPreflight(http:Request req) returns boolean =>
    req.method == http:OPTIONS && req.hasHeader(CORS_REQUEST_METHOD_HEADER);

# Request interceptor that authenticates every request and resolves the caller's
# identity. Registered via createInterceptors on the `http:InterceptableService`.
# The management API master switch needs no gate here: when
# `enableManagementApi = false` the listener is never created, so no request can reach
# this service.
#
# **Authentication** — every enabled scheme (JWT, basic, OAuth2, API key) is validated
# here; see `gateRequest`. A request carrying an invalid credential is refused,
# whatever else it carries, and one with no valid credential is refused when any
# scheme is enabled.
#
# **Identity** — in token mode (JWT/OAuth2) the caller's identity is extracted from
# the validated token's claims, and scopes are enforced when configured (see
# identity.bal).
service class ManagementGatewayInterceptor {
    *http:RequestInterceptor;

    resource function 'default [string... path](
            http:RequestContext ctx,
            http:Request req)
            returns http:Unauthorized|http:Forbidden|http:NextService|error? {
        // A CORS preflight never carries credentials; the listener answers it from the CORS config.
        if isCorsPreflight(req) {
            return ctx.next();
        }
        CallerIdentity|http:Unauthorized|http:Forbidden gate = gateRequest(req,
                path.length() > 0 ? path[0] : "", defaultGatewayConfig());
        if gate is CallerIdentity {
            ctx.set(CALLER_IDENTITY_CTX_KEY, gate);
            return ctx.next();
        }
        return gate;
    }
}

# Executes one management operation on behalf of the request's caller and maps the
# result to the HTTP response: the operation's status code and body, verbatim.
#
# + operation - The management operation to run
# + params - Operation parameters, keyed like the route's query/path/body parameters
# + ctx - The request context carrying the caller identity the gateway interceptor resolved
# + return - The operation's REST response
isolated function executeToResponse(management:Operation operation, map<json> params,
        http:RequestContext ctx) returns http:Response {
    CallerIdentity identity = callerIdentityOf(ctx);
    json|management:Error result = management:executeCommand({
        operation: operation,
        params: params,
        identity: {userId: identity.userId, roles: identity.roles, identitySource: identity.identitySource}
    });
    http:Response response = new;
    if result is management:Error {
        response.statusCode = statusCodeOf(result);
        response.setJsonPayload(management:toErrorJson(result));
        return response;
    }
    // Starting an instance creates a resource; every other operation reads or
    // mutates an existing one. A start that joined a running instance created nothing.
    response.statusCode = operation == management:START_INSTANCE && !joinedExisting(result)
        ? http:STATUS_CREATED : http:STATUS_OK;
    response.setJsonPayload(result);
    return response;
}

// Whether a start answered with the instance it joined rather than one it created.
isolated function joinedExisting(json result) returns boolean {
    return result is map<json> && result["started"] == false;
}

# Maps a reset request body to operation parameters.
#
# `reapply` is forwarded verbatim rather than unpacked here: a caller that sends it as
# something other than an object is reporting a malformed request, and this module does
# not decide what is malformed — the management module does, and rejects it by the same
# rule it applies to the exclusions inside it.
#
# + workflowId - The workflow instance ID from the path
# + runId - The run ID from the path, or `()` for the latest run
# + body - The request body
# + return - Parameters for `RESET_INSTANCE`
isolated function resetParams(string workflowId, string? runId, map<json> body) returns map<json> {
    map<json> params = {workflowId: workflowId};
    if runId is string {
        params["runId"] = runId;
    }
    foreach string name in ["resetType", "eventId", "reason", "reapply"] {
        json value = body[name];
        if value !is () {
            params[name] = value;
        }
    }
    return params;
}

# Maps a management error to the HTTP status code that represents it. This module
# owns the HTTP vocabulary; the management module reports *why* an operation
# failed as a protocol-independent `ErrorCode`, and only adapters like this one
# turn that reason into a wire-specific code.
#
# + err - The error a management operation returned
# + return - The corresponding HTTP status code
isolated function statusCodeOf(management:Error err) returns int {
    match management:errorCodeOf(err) {
        management:NOT_FOUND => {
            return http:STATUS_NOT_FOUND;
        }
        management:ACCESS_DENIED => {
            return http:STATUS_FORBIDDEN;
        }
        management:INVALID_REQUEST => {
            return http:STATUS_BAD_REQUEST;
        }
        management:CONFLICT => {
            return http:STATUS_CONFLICT;
        }
        management:INVALID_PAYLOAD => {
            return http:STATUS_UNPROCESSABLE_ENTITY;
        }
    }
    return http:STATUS_INTERNAL_SERVER_ERROR;
}

# Reads the caller identity the gateway interceptor stored in the request context.
#
# + ctx - The request context
# + return - The resolved identity; anonymous (no user, no roles) when absent —
#            the interceptor runs on every request, so absence is defensive only
isolated function callerIdentityOf(http:RequestContext ctx) returns CallerIdentity {
    if !ctx.hasKey(CALLER_IDENTITY_CTX_KEY) {
        return {};
    }
    CallerIdentity|error identity = ctx.getWithType(CALLER_IDENTITY_CTX_KEY);
    return identity is CallerIdentity ? identity : {};
}

isolated function errorBody(string message) returns map<json> {
    return {"error": {"message": message}};
}

# Splits the comma-separated `x-user-roles` header into role names.
#
# + rolesHeader - The header value, or `()` when absent
# + return - The role names; empty when the header is absent or blank
isolated function rolesFromHeader(string? rolesHeader) returns string[] {
    if rolesHeader is () || rolesHeader.trim().length() == 0 {
        return [];
    }
    return re `,`.split(rolesHeader).map(r => r.trim()).filter(r => r.length() > 0);
}

// Service value — attached to `mgmtListener` at base path `/workflow` by
// startManagementService(), which the module `init()` invokes. Kept as a service
// *value* (not a service declaration bound to a module listener) so this module fully
// owns the listener lifecycle.
// Implements `http:InterceptableService` to register the `ManagementGatewayInterceptor`.
// `@http:ServiceConfig` handles CORS only; authentication is the interceptor's (see "Authentication").
final http:InterceptableService mgmtService = @http:ServiceConfig {
    cors: buildCorsConfig()
} service object http:InterceptableService {

    # Returns the interceptor pipeline for this service.
    # + return - The `ManagementGatewayInterceptor` that enforces caller identity and API key auth.
    public function createInterceptors() returns ManagementGatewayInterceptor {
        return new ManagementGatewayInterceptor();
    }

    // ── Runtime ──────────────────────────────────────────────────────────────

    # Reports this worker's runtime state: the Temporal task queue it polls.
    #
    # + ctx - The request context carrying the resolved caller identity
    # + return - `{"taskQueue": "..."}`
    resource isolated function get runtime(
            http:RequestContext ctx) returns http:Response {
        return executeToResponse(management:GET_RUNTIME_INFO, {}, ctx);
    }

    // ── Definitions ──────────────────────────────────────────────────────────

    resource isolated function get definitions(
            http:RequestContext ctx) returns http:Response {
        return executeToResponse(management:LIST_DEFINITIONS, {}, ctx);
    }

    // ── Metadata ─────────────────────────────────────────────────────────────

    # Returns the program's workflow metadata document: its definitions, human tasks,
    # activities and agents with their schemas, and the build-time descriptor that carries
    # each workflow's graph.
    #
    # + ctx - The request context carrying the resolved caller identity
    # + return - The `WorkflowMetadata` document
    resource isolated function get metadata(
            http:RequestContext ctx) returns http:Response {
        return executeToResponse(management:GET_METADATA, {}, ctx);
    }

    // ── Workflow Instances — List & Start ─────────────────────────────────────

    resource isolated function get workflows(
            http:RequestContext ctx,
            string? status = (),
            string? workflowType = (),
            string? workflowId = (),
            string? startedBy = (),
            int 'limit = 20,
            string? pageToken = (),
            string? startTimeFrom = (),
            string? startTimeTo = (),
            string? closeTimeFrom = (),
            string? closeTimeTo = (),
            string? taskQueue = ()) returns http:Response {
        return executeToResponse(management:LIST_INSTANCES, {
            status: status,
            workflowType: workflowType,
            workflowId: workflowId,
            startedBy: startedBy,
            'limit: 'limit,
            pageToken: pageToken,
            startTimeFrom: startTimeFrom,
            startTimeTo: startTimeTo,
            closeTimeFrom: closeTimeFrom,
            closeTimeTo: closeTimeTo,
            taskQueue: taskQueue
        }, ctx);
    }

    resource isolated function post workflows(
            http:RequestContext ctx,
            @http:Payload map<json> body) returns http:Response {
        return executeToResponse(management:START_INSTANCE, body, ctx);
    }

    // ── Workflow Instance — Latest Run ───────────────────────────────────────
    // These routes omit {runId} and always target the latest (or currently-active) run.
    // The {runId} variants below pin the request to an exact run.

    resource isolated function get workflows/[string workflowId](
            http:RequestContext ctx) returns http:Response {
        return executeToResponse(management:GET_INSTANCE, {workflowId: workflowId}, ctx);
    }

    resource isolated function post workflows/[string workflowId]/suspend(
            http:RequestContext ctx) returns http:Response {
        return executeToResponse(management:SUSPEND_INSTANCE, {workflowId: workflowId}, ctx);
    }

    resource isolated function post workflows/[string workflowId]/wake(
            http:RequestContext ctx) returns http:Response {
        return executeToResponse(management:WAKE_INSTANCE, {workflowId: workflowId}, ctx);
    }

    resource isolated function post workflows/[string workflowId]/resume(
            http:RequestContext ctx) returns http:Response {
        return executeToResponse(management:RESUME_INSTANCE, {workflowId: workflowId}, ctx);
    }

    # Delivers a named data event to a running instance. The body is the payload, verbatim:
    # a workflow waiting on `dataEvents.approval` receives exactly what is posted here.
    resource isolated function post workflows/[string workflowId]/data/[string dataName](
            http:RequestContext ctx,
            @http:Payload json data = ()) returns http:Response {
        return executeToResponse(management:SEND_DATA_TO_INSTANCE,
                {workflowId: workflowId, dataName: dataName, data: data}, ctx);
    }

    resource isolated function post workflows/[string workflowId]/terminate(
            http:RequestContext ctx,
            @http:Payload map<json>? body = ()) returns http:Response {
        map<json> params = {workflowId: workflowId};
        if body is map<json> && body["reason"] is string {
            params["reason"] = body["reason"];
        }
        return executeToResponse(management:TERMINATE_INSTANCE, params, ctx);
    }

    resource isolated function post workflows/[string workflowId]/cancel(
            http:RequestContext ctx) returns http:Response {
        return executeToResponse(management:CANCEL_INSTANCE, {workflowId: workflowId}, ctx);
    }

    resource isolated function get workflows/[string workflowId]/history(
            http:RequestContext ctx) returns http:Response {
        return executeToResponse(management:GET_INSTANCE_HISTORY, {workflowId: workflowId}, ctx);
    }

    resource isolated function get workflows/[string workflowId]/activity\-tree(
            http:RequestContext ctx) returns http:Response {
        return executeToResponse(management:GET_INSTANCE_ACTIVITY_TREE, {workflowId: workflowId}, ctx);
    }

    resource isolated function get workflows/[string workflowId]/reset\-points(
            http:RequestContext ctx) returns http:Response {
        return executeToResponse(management:LIST_RESET_POINTS, {workflowId: workflowId}, ctx);
    }

    resource isolated function post workflows/[string workflowId]/reset(
            http:RequestContext ctx,
            @http:Payload map<json> body) returns http:Response {
        return executeToResponse(management:RESET_INSTANCE, resetParams(workflowId, (), body), ctx);
    }

    resource isolated function get workflows/[string workflowId]/execution\-graph(
            http:RequestContext ctx) returns http:Response {
        return executeToResponse(management:GET_INSTANCE_EXECUTION_GRAPH, {workflowId: workflowId}, ctx);
    }

    // ── Workflow Instance — Run-pinned ───────────────────────────────────────

    resource isolated function get workflows/[string workflowId]/[string runId](
            http:RequestContext ctx) returns http:Response {
        return executeToResponse(management:GET_INSTANCE, {workflowId: workflowId, runId: runId}, ctx);
    }

    resource isolated function post workflows/[string workflowId]/[string runId]/suspend(
            http:RequestContext ctx) returns http:Response {
        return executeToResponse(management:SUSPEND_INSTANCE, {workflowId: workflowId, runId: runId}, ctx);
    }

    resource isolated function post workflows/[string workflowId]/[string runId]/resume(
            http:RequestContext ctx) returns http:Response {
        return executeToResponse(management:RESUME_INSTANCE, {workflowId: workflowId, runId: runId}, ctx);
    }

    resource isolated function post workflows/[string workflowId]/[string runId]/terminate(
            http:RequestContext ctx,
            @http:Payload map<json>? body = ()) returns http:Response {
        map<json> params = {workflowId: workflowId, runId: runId};
        if body is map<json> && body["reason"] is string {
            params["reason"] = body["reason"];
        }
        return executeToResponse(management:TERMINATE_INSTANCE, params, ctx);
    }

    resource isolated function post workflows/[string workflowId]/[string runId]/cancel(
            http:RequestContext ctx) returns http:Response {
        return executeToResponse(management:CANCEL_INSTANCE, {workflowId: workflowId, runId: runId}, ctx);
    }

    resource isolated function get workflows/[string workflowId]/[string runId]/history(
            http:RequestContext ctx) returns http:Response {
        return executeToResponse(management:GET_INSTANCE_HISTORY, {workflowId: workflowId, runId: runId}, ctx);
    }

    resource isolated function get workflows/[string workflowId]/[string runId]/activity\-tree(
            http:RequestContext ctx) returns http:Response {
        return executeToResponse(management:GET_INSTANCE_ACTIVITY_TREE, {workflowId: workflowId, runId: runId}, ctx);
    }

    resource isolated function get workflows/[string workflowId]/[string runId]/reset\-points(
            http:RequestContext ctx) returns http:Response {
        return executeToResponse(management:LIST_RESET_POINTS, {workflowId: workflowId, runId: runId}, ctx);
    }

    resource isolated function post workflows/[string workflowId]/[string runId]/reset(
            http:RequestContext ctx,
            @http:Payload map<json> body) returns http:Response {
        return executeToResponse(management:RESET_INSTANCE, resetParams(workflowId, runId, body), ctx);
    }

    resource isolated function get workflows/[string workflowId]/[string runId]/execution\-graph(
            http:RequestContext ctx) returns http:Response {
        return executeToResponse(management:GET_INSTANCE_EXECUTION_GRAPH, {workflowId: workflowId, runId: runId}, ctx);
    }

    // ── Human Tasks ──────────────────────────────────────────────────────────

    resource isolated function get human\-tasks(
            http:RequestContext ctx,
            string? status = (),
            string? parentWorkflowId = (),
            string? parentWorkflowType = (),
            string? taskName = (),
            string? userRole = (),
            int 'limit = 20,
            string? pageToken = (),
            string? startTimeFrom = (),
            string? startTimeTo = (),
            string? closeTimeFrom = (),
            string? closeTimeTo = (),
            string? taskQueue = ()) returns http:Response {
        return executeToResponse(management:LIST_HUMAN_TASKS, {
            status: status,
            parentWorkflowId: parentWorkflowId,
            parentWorkflowType: parentWorkflowType,
            taskName: taskName,
            userRole: userRole,
            'limit: 'limit,
            pageToken: pageToken,
            startTimeFrom: startTimeFrom,
            startTimeTo: startTimeTo,
            closeTimeFrom: closeTimeFrom,
            closeTimeTo: closeTimeTo,
            taskQueue: taskQueue
        }, ctx);
    }

    resource isolated function get human\-tasks/pending\-count(
            http:RequestContext ctx,
            string? taskQueue = (), boolean all = false) returns http:Response {
        // The caller-independent total is a management view. Under scope enforcement it needs a manage
        // scope of either class; deployments without scopes keep the route as it was.
        string[] scopes = callerIdentityOf(ctx).scopes;
        if all && enforceScopes && scopes.indexOf(scopeHumanTaskManage) is ()
                && scopes.indexOf(scopeWorkflowManage) is () {
            http:Response denied = new;
            denied.statusCode = http:STATUS_FORBIDDEN;
            denied.setJsonPayload(errorBody("Counting every pending task requires the '" + scopeHumanTaskManage
                    + "' or '" + scopeWorkflowManage + "' scope"));
            return denied;
        }
        return executeToResponse(management:COUNT_PENDING_HUMAN_TASKS, {taskQueue: taskQueue, all: all}, ctx);
    }

    // Administration acts on human tasks and reviews alike, so it lives in the human-task scope class.
    resource isolated function post human\-tasks/[string taskId]/reassign(
            http:RequestContext ctx, @http:Payload map<json> audience) returns http:Response {
        map<json> params = audience.clone();
        params["taskId"] = taskId;
        params["kind"] = "HUMAN_TASK";
        return executeToResponse(management:REASSIGN_TASK, params, ctx);
    }

    resource isolated function post human\-tasks/[string taskId]/deadline(
            http:RequestContext ctx, @http:Payload map<json> body) returns http:Response {
        return executeToResponse(management:EXTEND_TASK_DEADLINE,
                {taskId: taskId, timeoutMillis: body["timeoutMillis"], kind: "HUMAN_TASK"}, ctx);
    }

    resource isolated function get human\-tasks/[string taskId](
            http:RequestContext ctx) returns http:Response {
        return executeToResponse(management:GET_HUMAN_TASK, {taskId: taskId}, ctx);
    }

    resource isolated function post human\-tasks/[string taskId]/complete(
            http:RequestContext ctx,
            @http:Payload map<json> body) returns http:Response {
        return executeToResponse(management:COMPLETE_HUMAN_TASK, {taskId: taskId, result: body["result"]}, ctx);
    }

    resource isolated function post human\-tasks/[string taskId]/'fail(
            http:RequestContext ctx,
            @http:Payload map<json> body) returns http:Response {
        map<json> params = {taskId: taskId, reason: body["reason"]};
        if body["details"] is map<json> {
            params["details"] = body["details"];
        }
        return executeToResponse(management:FAIL_HUMAN_TASK, params, ctx);
    }

    // Note: there is deliberately no cancel endpoint for human tasks. A task becomes
    // CANCELED only internally, when its parent workflow closes; admins can terminate
    // the task workflow (TERMINATED) via the workflow terminate endpoint instead.

    // ── Review Activities ────────────────────────────────────────────────────

    resource isolated function get review\-activities(
            http:RequestContext ctx,
            string? status = (),
            string? parentWorkflowId = (),
            string? taskName = (),
            int 'limit = 20,
            string? pageToken = (),
            string? startTimeFrom = (),
            string? startTimeTo = (),
            string? closeTimeFrom = (),
            string? closeTimeTo = (),
            string? taskQueue = ()) returns http:Response {
        return executeToResponse(management:LIST_REVIEW_ACTIVITIES, {
            status: status,
            parentWorkflowId: parentWorkflowId,
            taskName: taskName,
            'limit: 'limit,
            pageToken: pageToken,
            startTimeFrom: startTimeFrom,
            startTimeTo: startTimeTo,
            closeTimeFrom: closeTimeFrom,
            closeTimeTo: closeTimeTo,
            taskQueue: taskQueue
        }, ctx);
    }

    resource isolated function post review\-activities/[string taskId]/reassign(
            http:RequestContext ctx, @http:Payload map<json> audience) returns http:Response {
        map<json> params = audience.clone();
        params["taskId"] = taskId;
        params["kind"] = "REVIEW_ACTIVITY";
        return executeToResponse(management:REASSIGN_TASK, params, ctx);
    }

    resource isolated function post review\-activities/[string taskId]/deadline(
            http:RequestContext ctx, @http:Payload map<json> body) returns http:Response {
        return executeToResponse(management:EXTEND_TASK_DEADLINE,
                {taskId: taskId, timeoutMillis: body["timeoutMillis"], kind: "REVIEW_ACTIVITY"}, ctx);
    }

    resource isolated function get review\-activities/[string taskId](
            http:RequestContext ctx) returns http:Response {
        return executeToResponse(management:GET_REVIEW_ACTIVITY, {taskId: taskId}, ctx);
    }

    resource isolated function post review\-activities/[string taskId]/'proceed(
            http:RequestContext ctx) returns http:Response {
        return executeToResponse(management:DECIDE_REVIEW_ACTIVITY, {taskId: taskId, action: "proceed"}, ctx);
    }

    resource isolated function post review\-activities/[string taskId]/proceed\-with\-input(
            http:RequestContext ctx,
            @http:Payload map<json> body) returns http:Response {
        map<json> params = {taskId: taskId, action: "proceed-with-input"};
        if body["input"] is map<json> {
            params["input"] = body["input"];
        }
        return executeToResponse(management:DECIDE_REVIEW_ACTIVITY, params, ctx);
    }

    resource isolated function post review\-activities/[string taskId]/'reject(
            http:RequestContext ctx,
            @http:Payload map<json> body = {}) returns http:Response {
        map<json> params = {taskId: taskId, action: "reject"};
        if body["feedback"] is string {
            params["feedback"] = body["feedback"];
        }
        return executeToResponse(management:DECIDE_REVIEW_ACTIVITY, params, ctx);
    }

    // Retries or fails many failed-activity reviews in one call. The body names the
    // decision and the tasks: `taskIds` for an explicit selection, or
    // `parentWorkflowId` for every pending failure review of one workflow, optionally
    // narrowed by `activityName`. The decision is limited to retry or fail — there is
    // no body field for replacement arguments, so a bulk decision cannot change the
    // payload an activity is retried with.
    //
    // Responds 200 with a per-task report whenever the batch was accepted, including
    // when some tasks were skipped or failed; only a malformed selection is 400.
    resource isolated function post review\-activities/bulk\-retry(
            http:RequestContext ctx,
            @http:Payload map<json> body) returns http:Response {
        map<json> params = {};
        foreach string name in ["action", "taskIds", "parentWorkflowId", "activityName", "feedback"] {
            json value = body[name];
            if value !is () {
                params[name] = value;
            }
        }
        return executeToResponse(management:BULK_RETRY_REVIEW_ACTIVITIES, params, ctx);
    }

};
