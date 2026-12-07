package pl.ksef.session;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import pl.akmf.ksef.sdk.api.services.DefaultSignatureService;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

public class CheckSessionStatus {
    
    private static final ObjectMapper objectMapper = new ObjectMapper();
    
    public static void main(String[] args) throws Exception {
        long startTime = System.currentTimeMillis();
        OdooOutput output = new OdooOutput();
        
        try {
            // Tryb Odoo: --json-input w argumentach (tak wywołuje moduł) albo dane na stdin.
            // Samo System.in.available() nie wystarcza – dane mogą jeszcze nie dotrzeć.
            if (java.util.Arrays.asList(args).contains("--json-input") || System.in.available() > 0) {
                runOdooMode(output);
            } else {
                runLegacyMode(args, output);
            }
        } catch (Exception e) {
            output.success = false;
            output.error = e.getMessage();
            System.err.println("Error in CheckSessionStatus: " + e.getMessage());
            e.printStackTrace();
        }
        
        output.duration_ms = System.currentTimeMillis() - startTime;
        System.out.println(objectMapper.writeValueAsString(output));
    }
    
    private static void runOdooMode(OdooOutput output) throws Exception {
        // 1. Read JSON from stdin
        String jsonInput = readStdin();
        System.err.println("CheckSessionStatus: Received input length: " + jsonInput.length());
        
        // 2. Parse Odoo input (rozszerzony o config jak w Main.java)
        OdooInput odooInput = objectMapper.readValue(jsonInput, OdooInput.class);
        System.err.println("CheckSessionStatus: Parsed OdooInput, operation: " + odooInput.operation);
        
        if (!"check_status".equals(odooInput.operation)) {
            throw new IllegalArgumentException("Invalid operation. Expected 'check_status'");
        }
        
        // 3. Validate config
        validateConfig(odooInput.config);
        
        // 4. Extract base URL from config
        String baseUrl = getBaseUrlFromConfig(odooInput.config);
        
        // 5. Extract context and tokens
        Map<String, Object> outerContext = odooInput.context != null ? odooInput.context : new LinkedHashMap<>();
        Map<String, Object> context = (Map<String, Object>) outerContext.get("context");
        if (context == null) {
            if (outerContext.containsKey("runtime") || outerContext.containsKey("session")) {
                context = outerContext;
            } else {
                throw new IllegalArgumentException("context not found in input");
            }
        }
        
        // 6. Extract tokens from context
        Map<String, Object> tokensMap = (Map<String, Object>) context.get("tokens");
        if (tokensMap == null) {
            throw new IllegalArgumentException("tokens not found in context");
        }
        
        String accessToken = (String) tokensMap.get("accessToken");
        String accessTokenValidUntil = (String) tokensMap.get("accessTokenValidUntil");
        String refreshToken = (String) tokensMap.get("refreshToken");
        String refreshTokenValidUntil = (String) tokensMap.get("refreshTokenValidUntil");
        
        // 7. Extract session reference
        Map<String, Object> params = odooInput.params != null ? odooInput.params : new LinkedHashMap<>();
        String referenceNumber = (String) params.get("reference_number");
        
        Map<String, Object> sessionMap = (Map<String, Object>) context.get("session");
        String sessionRef;
        if (referenceNumber != null) {
            sessionRef = referenceNumber;
        } else if (sessionMap != null) {
            sessionRef = (String) sessionMap.get("referenceNumber");
        } else {
            throw new IllegalArgumentException("No session reference number provided");
        }
        
        System.err.println("CheckSessionStatus:");
        System.err.println("  Base URL: " + baseUrl);
        System.err.println("  Session Ref: " + sessionRef);
        System.err.println("  Access Token present: " + (accessToken != null));
        System.err.println("  Access Token expiry: " + accessTokenValidUntil);
        System.err.println("  Refresh Token present: " + (refreshToken != null));
        System.err.println("  Refresh Token expiry: " + refreshTokenValidUntil);
        
        // 8. Sprawdź ważność tokenów
        boolean accessTokenValid = isTokenValid(accessTokenValidUntil);
        boolean refreshTokenValid = isTokenValid(refreshTokenValidUntil);
        
        System.err.println("Token validity check:");
        System.err.println("  Access token valid: " + accessTokenValid);
        System.err.println("  Refresh token valid: " + refreshTokenValid);
        
        // 9. Główna logika: próbuj check status, refresh jeśli trzeba, reauth w ostateczności
        CheckStatusResult result = null;
        TokenBundle finalTokens = new TokenBundle(
            accessToken, accessTokenValidUntil, 
            refreshToken, refreshTokenValidUntil
        );
        
        String tokenStatus = "USED_AS_IS";
        
        if (accessTokenValid) {
            // Próbuj bezpośrednio z obecnym tokenem
            result = checkSessionStatus(baseUrl, sessionRef, accessToken);
            
            if (result.httpStatus == 401) {
                System.err.println("⚠️ Access token rejected (401), attempting refresh...");
                // Token jest "ważny" według daty, ale KSeF go odrzuca
                if (refreshTokenValid) {
                    try {
                        TokenBundle refreshed = refreshTokenViaRedeem(
                            baseUrl, accessToken, refreshToken, odooInput.credentials
                        );
                        finalTokens = refreshed;
                        tokenStatus = "REFRESHED_VIA_REDEEM";
                        
                        // Ponów check status z nowym tokenem
                        result = checkSessionStatus(baseUrl, sessionRef, finalTokens.accessToken);
                    } catch (Exception e) {
                        System.err.println("❌ Token refresh via redeem failed: " + e.getMessage());
                        tokenStatus = "REFRESH_FAILED";
                    }
                } else {
                    System.err.println("❌ Refresh token expired, cannot refresh");
                    tokenStatus = "REFRESH_TOKEN_EXPIRED";
                }
            }
        } else {
            // Access token nieważny
            if (refreshTokenValid) {
                System.err.println("⚠️ Access token expired, refreshing via redeem...");
                try {
                    TokenBundle refreshed = refreshTokenViaRedeem(
                        baseUrl, accessToken, refreshToken, odooInput.credentials
                    );
                    finalTokens = refreshed;
                    tokenStatus = "REFRESHED_VIA_REDEEM";
                    
                    // Check status z nowym tokenem
                    result = checkSessionStatus(baseUrl, sessionRef, finalTokens.accessToken);
                } catch (Exception e) {
                    System.err.println("❌ Token refresh via redeem failed: " + e.getMessage());
                    tokenStatus = "REFRESH_FAILED";
                }
            } else {
                System.err.println("❌ Both tokens expired, full reauth required");
                tokenStatus = "FULL_REAUTH_REQUIRED";
            }
        }
        
        // 10. Jeśli wszystko inne zawiodło, próbuj pełnej reauth
        if (result == null || result.httpStatus == 401) {
            if ("certificate".equals(odooInput.config.auth_type) && 
                odooInput.credentials != null &&
                odooInput.credentials.auth_certificate != null) {
                
                System.err.println("🔄 Attempting full reauthentication with XAdES...");
                try {
                    TokenBundle reauthTokens = performFullAuth(
                        baseUrl, 
                        odooInput.credentials,
                        odooInput.config
                    );
                    finalTokens = reauthTokens;
                    tokenStatus = "REAUTHENTICATED";
                    
                    // Check status z nowymi tokenami
                    result = checkSessionStatus(baseUrl, sessionRef, finalTokens.accessToken);
                } catch (Exception e) {
                    System.err.println("❌ Full reauthentication failed: " + e.getMessage());
                    throw new IllegalStateException("Full reauth failed: " + e.getMessage());
                }
            } else {
                throw new IllegalStateException("Cannot refresh or reauthenticate. Credentials missing.");
            }
        }
        
        // 11. Przygotuj output
        output.success = result != null && result.httpStatus >= 200 && result.httpStatus < 300;
        output.data = result != null ? result.toMap() : null;
        
        // 12. Przygotuj context z tokenami
        output.context = new LinkedHashMap<>();
        output.context.put("sessionReferenceNumber", sessionRef);
        output.context.put("timestamp", Instant.now().toString());
        output.context.put("tokenStatus", tokenStatus);
        output.context.put("operation", "check_status");
        if (result != null) {
            output.context.put("httpStatus", result.httpStatus);
        }
        
        // Tokeny do zwrotu
        Map<String, Object> outputTokens = new LinkedHashMap<>();
        outputTokens.put("accessToken", finalTokens.accessToken);
        outputTokens.put("accessTokenValidUntil", finalTokens.accessTokenValidUntil);
        outputTokens.put("refreshToken", finalTokens.refreshToken);
        outputTokens.put("refreshTokenValidUntil", finalTokens.refreshTokenValidUntil);
        output.context.put("tokens", outputTokens);
        
        System.err.println("✅ Check status completed. Token status: " + tokenStatus);
    }
    
    private static void runLegacyMode(String[] args, OdooOutput output) throws Exception {
        // Legacy mode pozostaje bez zmian dla kompatybilności
        String baseUrl = null;
        String sessionRef = null;
        String accessToken = null;
        boolean refreshTokenFlag = false;
        
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if ("--session-runtime".equals(arg) && i + 1 < args.length) {
                Path sessionFile = Path.of(args[++i]);
                System.err.println("Loading session runtime from: " + sessionFile);
                
                Map<String, Object> ctx = objectMapper.readValue(
                    Files.readString(sessionFile), Map.class);
                
                Map<String, Object> runtime = (Map<String, Object>) ctx.get("runtime");
                Map<String, Object> session = (Map<String, Object>) ctx.get("session");
                Map<String, Object> tokens = (Map<String, Object>) ctx.get("tokens");
                
                if (runtime != null) {
                    baseUrl = (String) runtime.get("baseUrl");
                }
                if (session != null) {
                    sessionRef = (String) session.get("referenceNumber");
                }
                if (tokens != null) {
                    accessToken = (String) tokens.get("accessToken");
                }
            } else if ("--base-url".equals(arg) && i + 1 < args.length) {
                baseUrl = args[++i];
            } else if ("--session-ref".equals(arg) && i + 1 < args.length) {
                sessionRef = args[++i];
            } else if ("--access-token".equals(arg) && i + 1 < args.length) {
                accessToken = args[++i];
            } else if ("--refresh-token".equals(arg)) {
                refreshTokenFlag = true;
            } else {
                System.err.println("Warning: Unknown argument: " + arg);
            }
        }
        
        if (baseUrl == null || sessionRef == null || accessToken == null) {
            throw new IllegalArgumentException("Missing required parameters");
        }
        
        CheckStatusResult result = checkSessionStatus(baseUrl, sessionRef, accessToken);
        
        output.success = result.httpStatus >= 200 && result.httpStatus < 300;
        output.data = result.toMap();
        
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("sessionReferenceNumber", sessionRef);
        context.put("timestamp", Instant.now().toString());
        context.put("operation", "check_status");
        context.put("httpStatus", result.httpStatus);
        
        output.context = context;
    }
    
    // ============================================
    // CORE METHODS
    // ============================================
    
    private static CheckStatusResult checkSessionStatus(
            String baseUrl, 
            String sessionRef, 
            String accessToken) throws Exception {
        
        String url = normalizeBaseUrl(baseUrl) + "/sessions/" + sessionRef;
        
        System.err.println("=== SESSION STATUS REQUEST ===");
        System.err.println("URL: " + url);
        System.err.println("Session: " + sessionRef);
        
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .build();
        
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + accessToken)
                .GET()
                .build();
        
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        
        System.err.println("=== RESPONSE ===");
        System.err.println("HTTP Status: " + resp.statusCode());
        
        CheckStatusResult result = new CheckStatusResult();
        result.httpStatus = resp.statusCode();
        
        if (resp.statusCode() == 200) {
            Map<String, Object> response = objectMapper.readValue(resp.body(), Map.class);
            result.response = response;
            
            // Extract status code
            if (response.containsKey("status")) {
                Map<String, Object> status = (Map<String, Object>) response.get("status");
                Object codeObj = status.get("code");
                
                if (codeObj instanceof Number) {
                    int code = ((Number) codeObj).intValue();
                    result.statusCode = code;
                    // opis z odpowiedzi KSeF ma pierwszeństwo przed słownikiem klienta
                    Object ksefDesc = status.get("description");
                    result.statusDescription = (ksefDesc instanceof String && !((String) ksefDesc).isBlank())
                            ? (String) ksefDesc : getStatusDescription(code);
                    
                    System.err.println("\n=== STATUS ANALYSIS ===");
                    System.err.println("Session Status: " + code + " - " + result.statusDescription);
                }
            }
            
            // Odrzucone faktury: przyczyna (np. duplikat) jest w statusie faktury, nie sesji
            Object failedObj = response.get("failedInvoiceCount");
            if (failedObj instanceof Number && ((Number) failedObj).intValue() > 0) {
                try {
                    result.failedInvoices = fetchFailedInvoices(httpClient, baseUrl, sessionRef, accessToken);
                    System.err.println("Failed invoices: " + result.failedInvoices.size());
                } catch (Exception e) {
                    result.failedInvoicesError = e.getClass().getSimpleName() + ": " + e.getMessage();
                    System.err.println("Cannot fetch failed invoices: " + result.failedInvoicesError);
                }
            }
            
            // Check for UPO
            if (response.containsKey("upo")) {
                Map<String, Object> upo = (Map<String, Object>) response.get("upo");
                result.hasUPO = true;
                
                if (upo.containsKey("pages") && upo.get("pages") != null) {
                    result.upoAvailable = true;
                    System.err.println("✓ UPO is available for download!");
                } else {
                    result.upoAvailable = false;
                    System.err.println("UPO field exists but pages are not ready yet");
                }
            } else {
                result.hasUPO = false;
                result.upoAvailable = false;
            }
        } else if (resp.statusCode() == 401) {
            System.err.println("⚠️ Unauthorized (401) - token invalid or expired");
        } else {
            System.err.println("Response body: " + resp.body());
        }
        
        return result;
    }
    
    /**
     * GET /sessions/{ref}/invoices/failed – odrzucone faktury sesji z kodem i opisem statusu
     * (np. 440 „Duplikat faktury”). Stronicowanie przez nagłówek x-continuation-token.
     */
    private static java.util.List<Map<String, Object>> fetchFailedInvoices(
            HttpClient httpClient, String baseUrl, String sessionRef, String accessToken) throws Exception {
        java.util.List<Map<String, Object>> failed = new java.util.ArrayList<>();
        String url = normalizeBaseUrl(baseUrl) + "/sessions/" + sessionRef + "/invoices/failed?pageSize=100";
        String continuation = null;
        for (int page = 0; page < 20; page++) {
            HttpRequest.Builder rb = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(30))
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer " + accessToken)
                    .GET();
            if (continuation != null) {
                rb.header("x-continuation-token", continuation);
            }
            HttpResponse<String> resp = httpClient.send(rb.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                throw new IllegalStateException("HTTP " + resp.statusCode() + " for /invoices/failed");
            }
            Map<String, Object> body = objectMapper.readValue(resp.body(), Map.class);
            Object list = body.get("invoices");
            if (list instanceof java.util.List) {
                for (Object o : (java.util.List<?>) list) {
                    if (!(o instanceof Map)) continue;
                    Map<String, Object> inv = (Map<String, Object>) o;
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("ordinalNumber", inv.get("ordinalNumber"));
                    item.put("invoiceNumber", inv.get("invoiceNumber"));
                    item.put("referenceNumber", inv.get("referenceNumber"));
                    item.put("ksefNumber", inv.get("ksefNumber"));
                    item.put("invoicingDate", inv.get("invoicingDate"));
                    Object st = inv.get("status");
                    if (st instanceof Map) {
                        Map<String, Object> stMap = (Map<String, Object>) st;
                        item.put("statusCode", stMap.get("code"));
                        item.put("statusDescription", stMap.get("description"));
                        item.put("statusDetails", stMap.get("details"));
                    }
                    failed.add(item);
                }
            }
            Object next = body.get("continuationToken");
            if (!(next instanceof String) || ((String) next).isBlank()) {
                break;
            }
            continuation = (String) next;
        }
        return failed;
    }
    
    private static TokenBundle refreshTokenViaRedeem(
            String baseUrl, 
            String accessToken,
            String refreshToken,
            Credentials credentials) throws Exception {
        
        String url = normalizeBaseUrl(baseUrl) + "/auth/token/redeem";
        
        System.err.println("=== TOKEN REFRESH VIA REDEEM ===");
        System.err.println("URL: " + url);
        
        HttpClient httpClient = createHttpClient(credentials);
        
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + accessToken)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        
        System.err.println("Refresh HTTP Status: " + resp.statusCode());
        
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("Token refresh failed: HTTP " + resp.statusCode() + 
                (resp.body() != null && !resp.body().isEmpty() ? "\nResponse: " + resp.body() : ""));
        }
        
        // Parse response
        Map<String, Object> response = objectMapper.readValue(resp.body(), Map.class);
        
        TokenBundle result = new TokenBundle();
        
        if (response.containsKey("accessToken")) {
            Map<String, Object> accessTokenMap = (Map<String, Object>) response.get("accessToken");
            result.accessToken = (String) accessTokenMap.get("token");
            result.accessTokenValidUntil = (String) accessTokenMap.get("validUntil");
        }
        
        if (response.containsKey("refreshToken")) {
            Map<String, Object> refreshTokenMap = (Map<String, Object>) response.get("refreshToken");
            result.refreshToken = (String) refreshTokenMap.get("token");
            result.refreshTokenValidUntil = (String) refreshTokenMap.get("validUntil");
        }
        
        System.err.println("✅ Token refreshed successfully");
        System.err.println("  New access token expiry: " + result.accessTokenValidUntil);
        System.err.println("  New refresh token expiry: " + result.refreshTokenValidUntil);
        
        return result;
    }
    
    private static TokenBundle performFullAuth(
            String baseUrl,
            Credentials credentials,
            Config config) throws Exception {
        
        System.err.println("=== FULL REAUTHENTICATION ===");
        System.err.println("Base URL: " + baseUrl);
        
        // 1. Create mTLS client
        HttpClient httpClient = createHttpClient(credentials);
        
        // 2. POST /auth/challenge
        HttpRequest challengeReq = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/auth/challenge"))
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
        
        HttpResponse<String> challengeResp = httpClient.send(challengeReq, HttpResponse.BodyHandlers.ofString());
        if (challengeResp.statusCode() != 200) {
            throw new RuntimeException("Auth challenge failed: " + challengeResp.statusCode() + " " + challengeResp.body());
        }
        
        Map<String, Object> challengeResponse = objectMapper.readValue(challengeResp.body(), Map.class);
        String challenge = (String) challengeResponse.get("challenge");
        
        // 3. Build and sign AuthTokenRequest XML
        String authTokenRequestXml = buildAuthTokenRequestXml(challenge, credentials.nip, "certificateSubject");
        
        // 4. Sign with XAdES
        KeyMaterial authCert = loadPkcs12FromBase64(
            credentials.auth_certificate,
            credentials.auth_password,
            credentials.auth_alias
        );
        
        DefaultSignatureService sig = new DefaultSignatureService();
        String signedXml = sig.sign(
            authTokenRequestXml.getBytes(StandardCharsets.UTF_8),
            authCert.cert,
            authCert.privateKey
        );
        
        // 5. POST /auth/xades-signature
        HttpRequest xadesReq = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/auth/xades-signature?verifyCertificateChain=false"))
                .header("Accept", "application/json")
                .header("Content-Type", "application/xml")
                .POST(HttpRequest.BodyPublishers.ofString(signedXml, StandardCharsets.UTF_8))
                .build();
        
        HttpResponse<String> initResp = httpClient.send(xadesReq, HttpResponse.BodyHandlers.ofString());
        if (initResp.statusCode() != 202) {
            throw new RuntimeException("XAdES signature failed: " + initResp.statusCode() + " " + initResp.body());
        }
        
        Map<String, Object> initResponse = objectMapper.readValue(initResp.body(), Map.class);
        String referenceNumber = (String) initResponse.get("referenceNumber");
        String authToken = (String) ((Map<String, Object>) initResponse.get("authenticationToken")).get("token");
        
        // 6. Poll for auth status
        Map<String, Object> status = pollAuthStatus(httpClient, baseUrl, authToken, referenceNumber, 500, 120);
        if (status == null || !"200".equals(String.valueOf(((Map<String, Object>) status.get("status")).get("code")))) {
            throw new IllegalStateException("Authentication failed");
        }
        
        // 7. Redeem token
        HttpRequest redeemReq = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/auth/token/redeem"))
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + authToken)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        
        HttpResponse<String> redeemResp = httpClient.send(redeemReq, HttpResponse.BodyHandlers.ofString());
        if (redeemResp.statusCode() != 200) {
            throw new RuntimeException("Token redeem failed: " + redeemResp.statusCode() + " " + redeemResp.body());
        }
        
        Map<String, Object> tokenResponse = objectMapper.readValue(redeemResp.body(), Map.class);
        
        TokenBundle result = new TokenBundle();
        
        if (tokenResponse.containsKey("accessToken")) {
            Map<String, Object> accessTokenMap = (Map<String, Object>) tokenResponse.get("accessToken");
            result.accessToken = (String) accessTokenMap.get("token");
            result.accessTokenValidUntil = (String) accessTokenMap.get("validUntil");
        }
        
        if (tokenResponse.containsKey("refreshToken")) {
            Map<String, Object> refreshTokenMap = (Map<String, Object>) tokenResponse.get("refreshToken");
            result.refreshToken = (String) refreshTokenMap.get("token");
            result.refreshTokenValidUntil = (String) refreshTokenMap.get("validUntil");
        }
        
        System.err.println("✅ Full reauthentication successful");
        System.err.println("  New access token expiry: " + result.accessTokenValidUntil);
        System.err.println("  New refresh token expiry: " + result.refreshTokenValidUntil);
        
        return result;
    }
    
    // ============================================
    // HELPER METHODS
    // ============================================
    
    private static HttpClient createHttpClient(Credentials credentials) throws Exception {
        if (credentials == null || credentials.auth_certificate == null) {
            return HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(15))
                    .build();
        }
        
        KeyMaterial authCert = loadPkcs12FromBase64(
            credentials.auth_certificate,
            credentials.auth_password,
            credentials.auth_alias
        );
        
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        ks.setKeyEntry("key", authCert.privateKey, "".toCharArray(), 
                      new java.security.cert.Certificate[]{authCert.cert});
        
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "".toCharArray());
        
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(kmf.getKeyManagers(), null, null);
        
        return HttpClient.newBuilder()
                .sslContext(ssl)
                .connectTimeout(Duration.ofSeconds(15))
                .build();
    }
    
    private static KeyMaterial loadPkcs12FromBase64(String base64Content, String password, String alias) throws Exception {
        if (base64Content == null) {
            throw new IllegalArgumentException("Certificate content is null");
        }
        
        byte[] p12Bytes = Base64.getDecoder().decode(base64Content);
        
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = new ByteArrayInputStream(p12Bytes)) {
            ks.load(in, password.toCharArray());
        }
        
        String certAlias = alias != null ? alias : "1";
        X509Certificate cert = (X509Certificate) ks.getCertificate(certAlias);
        
        if (cert == null) {
            var aliases = ks.aliases();
            while (aliases.hasMoreElements()) {
                String a = aliases.nextElement();
                if (ks.isCertificateEntry(a)) {
                    cert = (X509Certificate) ks.getCertificate(a);
                    break;
                }
            }
        }
        
        if (cert == null) throw new IllegalStateException("No certificate found");
        
        PrivateKey pk = (PrivateKey) ks.getKey(certAlias, password.toCharArray());
        if (pk == null) {
            var aliases = ks.aliases();
            while (aliases.hasMoreElements()) {
                String a = aliases.nextElement();
                if (ks.isKeyEntry(a)) {
                    pk = (PrivateKey) ks.getKey(a, password.toCharArray());
                    break;
                }
            }
        }
        
        if (pk == null) throw new IllegalStateException("No private key found");
        
        return new KeyMaterial(cert, pk);
    }
    
    private static Map<String, Object> pollAuthStatus(
            HttpClient httpClient, 
            String baseUrl, 
            String authToken,
            String referenceNumber,
            int pollIntervalMillis,
            int pollTimeoutSeconds) throws Exception {
        
        long deadline = System.currentTimeMillis() + (pollTimeoutSeconds * 1000L);
        
        while (System.currentTimeMillis() < deadline) {
            HttpRequest statusReq = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/auth/" + referenceNumber))
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer " + authToken)
                    .GET()
                    .build();
            
            HttpResponse<String> statusResp = httpClient.send(statusReq, HttpResponse.BodyHandlers.ofString());
            if (statusResp.statusCode() != 200) {
                throw new RuntimeException("Auth status check failed: " + statusResp.statusCode() + " " + statusResp.body());
            }
            
            Map<String, Object> status = objectMapper.readValue(statusResp.body(), Map.class);
            Map<String, Object> statusInfo = (Map<String, Object>) status.get("status");
            
            if (statusInfo != null) {
                int code = ((Number) statusInfo.get("code")).intValue();
                if (code == 100) {
                    Thread.sleep(pollIntervalMillis);
                    continue;
                } else if (code == 200) {
                    return status;
                } else {
                    throw new IllegalStateException("Auth failed with code: " + code);
                }
            }
            
            Thread.sleep(pollIntervalMillis);
        }
        
        throw new IllegalStateException("Auth polling timeout");
    }
    
    private static String buildAuthTokenRequestXml(String challenge, String nip, String subjectIdentifierType) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<AuthTokenRequest xmlns=\"http://ksef.mf.gov.pl/auth/token/2.0\">"
                + "<Challenge>" + escapeXml(challenge) + "</Challenge>"
                + "<ContextIdentifier><Nip>" + escapeXml(nip) + "</Nip></ContextIdentifier>"
                + "<SubjectIdentifierType>" + escapeXml(subjectIdentifierType) + "</SubjectIdentifierType>"
                + "</AuthTokenRequest>";
    }
    
    private static String escapeXml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }
    
    private static boolean isTokenValid(String validUntil) {
        if (validUntil == null || validUntil.trim().isEmpty()) {
            return false;
        }
        
        try {
            OffsetDateTime expiry = OffsetDateTime.parse(validUntil);
            OffsetDateTime now = OffsetDateTime.now();
            
            // Token ważny jeśli nie wygasł i ma co najmniej 30 sekund ważności
            return now.plusSeconds(30).isBefore(expiry);
        } catch (Exception e) {
            System.err.println("Warning: Could not parse token expiry date: " + validUntil);
            return false;
        }
    }
    
    private static void validateConfig(Config config) {
        if (config == null) {
            throw new IllegalArgumentException("Missing 'config' section");
        }
        if (!"test".equals(config.environment) && !"production".equals(config.environment)) {
            throw new IllegalArgumentException("config.environment must be 'test' or 'production'");
        }
    }
    
    private static String getBaseUrlFromConfig(Config config) {
		// PRIORYTET 1: Użyj base_url z config
		if (config.base_url != null && !config.base_url.trim().isEmpty()) {
			return normalizeBaseUrl(config.base_url);
		}
		
		// PRIORYTET 2: Domyślne URL-e na podstawie środowiska
		if ("test".equals(config.environment)) {
			return "https://api-test.ksef.mf.gov.pl/api/v2";
		} else {
			return "https://api.ksef.mf.gov.pl/api/v2";
		}
	}
    
    private static String getStatusDescription(int code) {
        switch (code) {
            case 100: return "Sesja OTWARTA - przyjmuje faktury";
            case 110: return "Sesja ZAMKNIĘTA - generowanie UPO w toku";
            case 120: return "Sesja ZAMKNIĘTA - UPO gotowe";
            case 130: return "Sesja ODRZUCONA - błąd";
            case 140: return "Sesja ANULOWANA";
			case 200: return "Sesja interaktywna przetworzona pomyślnie";
            default: return "Nieznany kod statusu: " + code;
        }
    }
    
    private static String readStdin() throws Exception {
        try (InputStream is = System.in) {
            byte[] bytes = is.readAllBytes();
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }
    
    private static String normalizeBaseUrl(String url) {
		if (url == null) return "";
		
		// Usuń końcowy slash
		String normalized = url.endsWith("/") ? 
			url.substring(0, url.length() - 1) : url;
		
		// Dodaj /api/v2 jeśli brakuje
		if (!normalized.endsWith("/api/v2")) {
			normalized = normalized + "/api/v2";
		}
		
		return normalized;
	}
    
    // ============================================
    // DTO CLASSES
    // ============================================
    
    // Rozszerzone DTO dla Odoo input (jak w Main.java)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class OdooInput {
        public String operation;
        public Config config;
        public Credentials credentials;
        public Map<String, Object> context;
        public Map<String, Object> params;
        public Map<String, Object> metadata;
    }
    
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Config {
        public String environment;
        public String auth_type;
        public String company_nip;
		public String base_url;
    }
    
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Credentials {
        public String auth_certificate;
        public String auth_password;
        public String auth_alias;
        public String sign_certificate;
        public String sign_password;
        public String sign_alias;
        public String mf_public_key;
        public String nip;
        public String jet_api_key;
        public String jet_api_token;
    }
    
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class OdooOutput {
        public boolean success = false;
        public String error;
        public Map<String, Object> data;
        public Map<String, Object> context;
        public long duration_ms;
    }
    
    // Helper classes
    static class CheckStatusResult {
        int httpStatus;
        int statusCode;
        String statusDescription;
        boolean hasUPO;
        boolean upoAvailable;
        Map<String, Object> response;
        java.util.List<Map<String, Object>> failedInvoices;
        String failedInvoicesError;
        
        Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("httpStatus", httpStatus);
            map.put("statusCode", statusCode);
            map.put("statusDescription", statusDescription);
            map.put("hasUPO", hasUPO);
            map.put("upoAvailable", upoAvailable);
            if (failedInvoices != null) {
                map.put("failedInvoices", failedInvoices);
            }
            if (failedInvoicesError != null) {
                map.put("failedInvoicesError", failedInvoicesError);
            }
            if (response != null) {
                map.put("response", response);
            }
            return map;
        }
    }
    
    static class TokenBundle {
        String accessToken;
        String accessTokenValidUntil;
        String refreshToken;
        String refreshTokenValidUntil;
        
        TokenBundle() {}
        
        TokenBundle(String accessToken, String accessTokenValidUntil, 
                   String refreshToken, String refreshTokenValidUntil) {
            this.accessToken = accessToken;
            this.accessTokenValidUntil = accessTokenValidUntil;
            this.refreshToken = refreshToken;
            this.refreshTokenValidUntil = refreshTokenValidUntil;
        }
    }
    
    static class KeyMaterial {
        final X509Certificate cert;
        final PrivateKey privateKey;
        
        KeyMaterial(X509Certificate cert, PrivateKey privateKey) {
            this.cert = cert;
            this.privateKey = privateKey;
        }
    }
}
