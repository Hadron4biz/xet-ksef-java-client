package pl.ksef.auth;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.yaml.snakeyaml.Yaml;
import pl.akmf.ksef.sdk.api.services.DefaultSignatureService;
import pl.akmf.ksef.sdk.client.model.auth.AuthenticationChallengeResponse;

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
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

public class Main {
    
    private static final ObjectMapper om = JsonMapper.builder()
        .findAndAddModules()
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .build();

    public static void main(String[] args) throws Exception {
        Args a = Args.parse(args);
        
        KsefResult result;
        
        if (a.jsonInput) {
            // JSON mode (Odoo): każdy błąd zwracany jako JSON {"success": false, "error": ...}
            // z kodem wyjścia 0 – moduł przy kodzie różnym od 0 nie czyta wyniku.
            long start = System.currentTimeMillis();
            try {
                String inputJson = new String(System.in.readAllBytes(), StandardCharsets.UTF_8);
                if (inputJson.isBlank()) {
                    throw new IllegalArgumentException("Empty input – expected JSON on stdin");
                }
                KsefInput input = om.readValue(inputJson, KsefInput.class);
                validateJsonInput(input);
                result = executeJsonAuth(input);
            } catch (Exception e) {
                result = new KsefResult();
                result.success = false;
                result.operation = "auth";
                // getOriginalMessage – bez fragmentu danych wejściowych (mogą zawierać hasła)
                String msg = (e instanceof com.fasterxml.jackson.core.JsonProcessingException)
                        ? ((com.fasterxml.jackson.core.JsonProcessingException) e).getOriginalMessage()
                        : e.getMessage();
                result.error = e.getClass().getSimpleName() + ": " + msg;
                result.duration_ms = System.currentTimeMillis() - start;
            }
            
        } else if (a.configPath != null) {
            // Legacy YAML mode - IDENTYCZNY z MainLegacy.java
            result = executeLegacyAuth(a.configPath, a.pollIntervalMillis, a.pollTimeoutSeconds);
            
        } else {
            throw new IllegalArgumentException("Either --json-input or -c config.yml must be provided");
        }
        
        // Output
        if ("file".equalsIgnoreCase(a.outMode)) {
            saveToFiles(result, a.outDir);
        } else if ("runtime".equalsIgnoreCase(a.outMode)) {
            // Output format IDENTYCZNY z MainLegacy.java
            if (result.success && result.context != null) {
                // Tworzymy output dokładnie taki sam jak w MainLegacy.java
				Map<String, Object> runtimeOutput = new LinkedHashMap<>();
        
				// runtime
				Map<String, Object> runtime = new LinkedHashMap<>();
				runtime.put("baseUrl", result.context.runtime.baseUrl);
				runtime.put("integrationMode", result.context.runtime.integrationMode);
				
				// Dodajemy oba pola - backend zdecyduje którego użyć
				if (result.context.runtime.mfPublicKeyPath != null) {
					runtime.put("mfPublicKeyPath", result.context.runtime.mfPublicKeyPath);
				}
				if (result.context.runtime.mfPublicKeyContent != null) {
					runtime.put("mfPublicKeyContent", result.context.runtime.mfPublicKeyContent);
				}
				
				runtimeOutput.put("runtime", runtime);
				
				// context
				Map<String, Object> context = new LinkedHashMap<>();
				context.put("nip", result.context.context.nip);
				runtimeOutput.put("context", context);
				
				// tokens
				Map<String, Object> tokens = new LinkedHashMap<>();
				tokens.put("accessToken", result.context.tokens.accessToken);
				tokens.put("accessTokenValidUntil", result.context.tokens.accessTokenValidUntil);
				tokens.put("refreshToken", result.context.tokens.refreshToken);
				tokens.put("refreshTokenValidUntil", result.context.tokens.refreshTokenValidUntil);
				runtimeOutput.put("tokens", tokens);
				
				System.out.println(om.writerWithDefaultPrettyPrinter().writeValueAsString(runtimeOutput));
            } else {
                System.out.println(om.writerWithDefaultPrettyPrinter().writeValueAsString(result));
            }
        } else {
            System.out.println(om.writerWithDefaultPrettyPrinter().writeValueAsString(result));
        }
    }
    
    // ============================================
    // LEGACY AUTH - KOPIA LOGIKI Z MainLegacy.java
    // ============================================
    private static KsefResult executeLegacyAuth(String configPath, int pollIntervalMillis, int pollTimeoutSeconds) throws Exception {
        KsefResult result = new KsefResult();
        result.operation = "auth";
        
        long startTime = System.currentTimeMillis();
        
        try {
            // 1. Load YAML config - IDENTYCZNIE jak w MainLegacy.java
            Map<String, Object> cfg;
            try (InputStream in = Files.newInputStream(Path.of(configPath))) {
                cfg = new Yaml().load(in);
            }
            
            @SuppressWarnings("unchecked")
            Map<String, Object> ksef = (Map<String, Object>) cfg.get("ksef");
            @SuppressWarnings("unchecked")
            Map<String, Object> api = (Map<String, Object>) ksef.get("api");
            @SuppressWarnings("unchecked")
            Map<String, Object> auth = (Map<String, Object>) ksef.get("auth");
            @SuppressWarnings("unchecked")
            Map<String, Object> sign = (Map<String, Object>) ksef.get("sign");
            
            String baseUrl = (String) api.get("baseUrl");
            if (baseUrl.endsWith("/")) baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
            
            String mfPublicKeyPath = (String) api.get("publicmfkey");
            
            // Pobierz NIP - IDENTYCZNIE jak w MainLegacy.java
            String nip = readNipFromConfigOrFail(ksef);
            
            // 2. mTLS HttpClient using AUTH keystore - IDENTYCZNIE
            HttpClient http = buildMtlsClient(auth, ksef);
            
            // 3. POST /auth/challenge - IDENTYCZNIE
            HttpRequest challengeReq = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/auth/challenge"))
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
            
            HttpResponse<String> challengeResp = http.send(challengeReq, HttpResponse.BodyHandlers.ofString());
            if (challengeResp.statusCode() != 200) {
                fail("KSeF error on /auth/challenge (expected 200)", challengeResp);
            }
            
            AuthenticationChallengeResponse challenge = om.readValue(challengeResp.body(), AuthenticationChallengeResponse.class);
            
            // 4. Build AuthTokenRequest XML - IDENTYCZNIE
            String authTokenRequestXml = buildAuthTokenRequestXml(
                challenge.getChallenge(),
                nip,
                "certificateSubject",
				baseUrl
            );
            
            // 5. XAdES sign AuthTokenRequest XML. - IDENTYCZNIE
            // UŻYWA AUTH CERTYFIKATU DO PODPISU (jak w oryginale!)
            KeyMaterial authMat = readPkcs12(auth);  // ← AUTH, nie SIGN!
            DefaultSignatureService sig = new DefaultSignatureService();
            String signedXml = sig.sign(
                authTokenRequestXml.getBytes(StandardCharsets.UTF_8),
                authMat.cert,          // ← AUTH cert
                authMat.privateKey     // ← AUTH private key
            );
            
            // 6. POST /auth/xades-signature - IDENTYCZNIE
            HttpRequest xadesReq = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/auth/xades-signature?verifyCertificateChain=false"))
                .header("Accept", "application/json")
                .header("Content-Type", "application/xml")
                .POST(HttpRequest.BodyPublishers.ofString(signedXml, StandardCharsets.UTF_8))
                .build();
            
            HttpResponse<String> initResp = http.send(xadesReq, HttpResponse.BodyHandlers.ofString());
            if (initResp.statusCode() != 202) {
                fail("KSeF error on /auth/xades-signature (expected 202)", initResp);
            }
            
            AuthenticationInitResponse init = om.readValue(initResp.body(), AuthenticationInitResponse.class);
            
            // 7. Poll GET /auth/{referenceNumber} - IDENTYCZNIE
            AuthenticationOperationStatusResponse status = pollAuthStatus(http, baseUrl, om, init, pollIntervalMillis, pollTimeoutSeconds);
            if (status.status == null || status.status.code != 200) {
                throw new IllegalStateException("Uwierzytelnianie NIE zakończyło się sukcesem. status="
                    + (status.status == null ? "null" : (status.status.code + " " + status.status.description)));
            }
            
            // 8. POST /auth/token/redeem - IDENTYCZNIE
            HttpRequest redeemReq = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/auth/token/redeem"))
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + init.authenticationToken.token)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
            
            HttpResponse<String> redeemResp = http.send(redeemReq, HttpResponse.BodyHandlers.ofString());
            if (redeemResp.statusCode() != 200) {
                fail("KSeF error on /auth/token/redeem (expected 200)", redeemResp);
            }
            
            AuthenticationTokensResponse tokens = om.readValue(redeemResp.body(), AuthenticationTokensResponse.class);
            
            // 9. Build runtime contract - IDENTYCZNIE
            AuthRuntimeContext runtimeCtx = buildAuthRuntimeContext(baseUrl, mfPublicKeyPath, nip, tokens);
            
            // 10. Prepare result
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("referenceNumber", init.referenceNumber);
            data.put("authenticationToken", init.authenticationToken.token);
            data.put("authenticationTokenValidUntil", init.authenticationToken.validUntil);
            result.data = data;
            result.success = true;
            
            // 11. Convert to KsefContext
            KsefContext ksefContext = new KsefContext();
            
            RuntimeContext runtime = new RuntimeContext();
            runtime.baseUrl = runtimeCtx.runtime.baseUrl;
            runtime.integrationMode = runtimeCtx.runtime.integrationMode;
            runtime.mfPublicKeyPath = runtimeCtx.runtime.mfPublicKeyPath;
            
            Context context = new Context();
            context.nip = runtimeCtx.context.nip;
            
            Tokens tokenData = new Tokens();
            tokenData.accessToken = runtimeCtx.tokens.accessToken;
            tokenData.accessTokenValidUntil = runtimeCtx.tokens.accessTokenValidUntil;
            tokenData.refreshToken = runtimeCtx.tokens.refreshToken;
            tokenData.refreshTokenValidUntil = runtimeCtx.tokens.refreshTokenValidUntil;
            
            ksefContext.runtime = runtime;
            ksefContext.context = context;
            ksefContext.tokens = tokenData;
            
            result.context = ksefContext;
            
        } catch (Exception e) {
            result.success = false;
            result.error = e.getMessage();
        }
        
        result.duration_ms = System.currentTimeMillis() - startTime;
        return result;
    }
    
    // ============================================
    // METODY Z MainLegacy.java (KOPIE)
    // ============================================
    
    private static HttpClient buildMtlsClient(Map<String, Object> auth, Map<String, Object> ksef) throws Exception {
        @SuppressWarnings("unchecked")
        Map<String, Object> timeouts = (Map<String, Object>) ksef.get("timeouts");
        int connectSeconds = timeouts != null && timeouts.get("connectSeconds") != null ? 
            (Integer) timeouts.get("connectSeconds") : 10;
        
        @SuppressWarnings("unchecked")
        Map<String, Object> authKs = (Map<String, Object>) auth.get("keystore");
        
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(Path.of((String) authKs.get("path")))) {
            ks.load(in, ((String) authKs.get("password")).toCharArray());
        }
        
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, ((String) authKs.get("password")).toCharArray());
        
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(kmf.getKeyManagers(), null, null);
        
        return HttpClient.newBuilder()
            .sslContext(ssl)
            .connectTimeout(Duration.ofSeconds(connectSeconds))
            .version(HttpClient.Version.HTTP_1_1)
            .build();
    }
    
    private static KeyMaterial readPkcs12(Map<String, Object> section) throws Exception {
        @SuppressWarnings("unchecked")
        Map<String, Object> ksCfg = (Map<String, Object>) section.get("keystore");
        
        String path = (String) ksCfg.get("path");
        String password = (String) ksCfg.get("password");
        String alias = (String) ksCfg.get("alias");
        
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(Path.of(path))) {
            ks.load(in, password.toCharArray());
        }
        
        X509Certificate cert = (X509Certificate) ks.getCertificate(alias);
        if (cert == null) throw new IllegalStateException("No certificate in keystore for alias: " + alias);
        
        PrivateKey pk = (PrivateKey) ks.getKey(alias, password.toCharArray());
        if (pk == null) throw new IllegalStateException("No private key in keystore for alias: " + alias);
        
        return new KeyMaterial(cert, pk);
    }
    
    private static String readNipFromConfigOrFail(Map<String, Object> ksef) {
        @SuppressWarnings("unchecked")
        Map<String, Object> ctx = (Map<String, Object>) ksef.get("context");
        if (ctx != null && ctx.get("nip") != null) {
            return String.valueOf(ctx.get("nip"));
        }
        
        @SuppressWarnings("unchecked")
        Map<String, Object> ctxId = (Map<String, Object>) ksef.get("contextIdentifier");
        if (ctxId != null && ctxId.get("value") != null) {
            return String.valueOf(ctxId.get("value"));
        }
        
        throw new IllegalStateException("Missing NIP in config. Add either ksef.context.nip or ksef.contextIdentifier.value");
    }
    
    private static void fail(String msg, HttpResponse<String> resp) {
        String body = resp.body() == null ? "" : resp.body();
        throw new IllegalStateException(msg + " HTTP " + resp.statusCode() + " body=" + body);
    }
    
    private static AuthenticationOperationStatusResponse pollAuthStatus(
            HttpClient http,
            String baseUrl,
            ObjectMapper om,
            AuthenticationInitResponse init,
            int pollIntervalMillis,
            int pollTimeoutSeconds
    ) throws Exception {
        long deadline = System.currentTimeMillis() + (pollTimeoutSeconds * 1000L);
        AuthenticationOperationStatusResponse status = null;
        
        while (System.currentTimeMillis() < deadline) {
            HttpRequest statusReq = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/auth/" + init.referenceNumber))
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + init.authenticationToken.token)
                .GET()
                .build();
            
            HttpResponse<String> statusResp = http.send(statusReq, HttpResponse.BodyHandlers.ofString());
            if (statusResp.statusCode() != 200) {
                fail("KSeF error on GET /auth/{referenceNumber} (expected 200)", statusResp);
            }
            
            status = om.readValue(statusResp.body(), AuthenticationOperationStatusResponse.class);
            
            if (status.status != null && status.status.code == 100) {
                Thread.sleep(pollIntervalMillis);
                continue;
            }
            break;
        }
        
        if (status == null) {
            throw new IllegalStateException("Auth status is null (unexpected).");
        }
        return status;
    }
    
    private static AuthRuntimeContext buildAuthRuntimeContext(
            String baseUrl,
            String mfPublicKeyPath,
            String nip,
            AuthenticationTokensResponse tokens
    ) {
        AuthRuntimeContext ctx = new AuthRuntimeContext();
        
        AuthRuntimeContext.Runtime rt = new AuthRuntimeContext.Runtime();
        rt.baseUrl = baseUrl;
        rt.mfPublicKeyPath = mfPublicKeyPath;
        String u = baseUrl == null ? "" : baseUrl.toLowerCase();
        rt.integrationMode = (u.contains("ksef-test") || u.contains("test")) ? "TEST" : "PROD";
        
        AuthRuntimeContext.Context c = new AuthRuntimeContext.Context();
        c.nip = nip;
        
        AuthRuntimeContext.Tokens t = new AuthRuntimeContext.Tokens();
        t.accessToken = tokens != null && tokens.accessToken != null ? tokens.accessToken.token : null;
        t.accessTokenValidUntil = tokens != null && tokens.accessToken != null ? tokens.accessToken.validUntil : null;
        t.refreshToken = tokens != null && tokens.refreshToken != null ? tokens.refreshToken.token : null;
        t.refreshTokenValidUntil = tokens != null && tokens.refreshToken != null ? tokens.refreshToken.validUntil : null;
        
        ctx.runtime = rt;
        ctx.context = c;
        ctx.tokens = t;
        
        return ctx;
    }
    
    // ============================================
    // JSON AUTH (używa AUTH do podpisu!)
    // ============================================
    private static KsefResult executeJsonAuth(KsefInput input) throws Exception {
        KsefResult result = new KsefResult();
        result.operation = "auth";
        
        long startTime = System.currentTimeMillis();
        
        try {
            // 1. Build configuration
			String baseUrl = input.config.base_url;

			// System.out.println("⚠️  [DEBUG] input.config.base_url = " + input.config.base_url);
			// System.out.println("👉 [DEBUG] input.config.environment = " + input.config.environment);

			if (baseUrl == null || baseUrl.isEmpty()) {
				// Fallback do domyślnego
				baseUrl = input.config.environment.equals("test") 
				? "https://api-test.ksef.mf.gov.pl/api/v2" 
				: "https://api.ksef.mf.gov.pl/api/v2";
			}

			// System.out.println("🚩  [DEBUG] baseUrl = " + baseUrl);

			// Upewnij się, że baseUrl nie kończy się slash
			if (baseUrl.endsWith("/")) {
				baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
			}
            
            String mfPublicKeyContent = input.credentials.mf_public_key;
            String nip = input.credentials.nip;
            
            // 2. Create HttpClient with mTLS from AUTH certificate
            HttpClient http;
            if ("certificate".equals(input.config.auth_type)) {
                // Użyj AUTH certyfikatu do mTLS
                KeyMaterial authCert = loadPkcs12FromBase64(
                    input.credentials.auth_certificate,
                    input.credentials.auth_password,
                    input.credentials.auth_alias
                );
                http = buildMtlsClient(authCert, 10);
            } else {
                http = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(10))
                    .version(HttpClient.Version.HTTP_1_1)
                    .build();
            }
            
            // 3. POST /auth/challenge
            HttpRequest challengeReq = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/auth/challenge"))
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
            
            HttpResponse<String> challengeResp = http.send(challengeReq, HttpResponse.BodyHandlers.ofString());
            if (challengeResp.statusCode() != 200) {
                throw new RuntimeException("Auth challenge failed: " + challengeResp.statusCode() + " " + challengeResp.body());
            }
            
            AuthenticationChallengeResponse challenge = om.readValue(challengeResp.body(), AuthenticationChallengeResponse.class);
            
            // 4. Build and sign AuthTokenRequest
            String authTokenRequestXml = buildAuthTokenRequestXml(challenge.getChallenge(), nip, "certificateSubject", baseUrl);
            
            // KLUCZOWA ZMIANA: Użyj AUTH certyfikatu do podpisu XAdES (jak w legacy)!
            KeyMaterial authCert = loadPkcs12FromBase64(
                input.credentials.auth_certificate,  // ← AUTH cert do podpisu!
                input.credentials.auth_password,
                input.credentials.auth_alias
            );
            
            DefaultSignatureService sig = new DefaultSignatureService();
            String signedXml = sig.sign(
                authTokenRequestXml.getBytes(StandardCharsets.UTF_8),
                authCert.cert,          // ← AUTH cert
                authCert.privateKey     // ← AUTH private key
            );
            
            // 5. POST /auth/xades-signature
            HttpRequest xadesReq = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/auth/xades-signature?verifyCertificateChain=false"))
                .header("Accept", "application/json")
                .header("Content-Type", "application/xml")
                .POST(HttpRequest.BodyPublishers.ofString(signedXml, StandardCharsets.UTF_8))
                .build();
            
            HttpResponse<String> initResp = http.send(xadesReq, HttpResponse.BodyHandlers.ofString());
            if (initResp.statusCode() != 202) {
                throw new RuntimeException("XAdES signature failed: " + initResp.statusCode() + " " + initResp.body());
            }
            
            AuthenticationInitResponse init = om.readValue(initResp.body(), AuthenticationInitResponse.class);
            
            // 6. Poll for auth status
            AuthenticationOperationStatusResponse status = pollAuthStatus(http, baseUrl, om, init, 500, 120);
            if (status.status == null || status.status.code != 200) {
                throw new IllegalStateException("Authentication failed: " + 
                    (status.status == null ? "null" : status.status.code + " " + status.status.description));
            }
            
            // 7. Redeem token
            HttpRequest redeemReq = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/auth/token/redeem"))
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + init.authenticationToken.token)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
            
            HttpResponse<String> redeemResp = http.send(redeemReq, HttpResponse.BodyHandlers.ofString());
            if (redeemResp.statusCode() != 200) {
                throw new RuntimeException("Token redeem failed: " + redeemResp.statusCode() + " " + redeemResp.body());
            }
            
            AuthenticationTokensResponse tokens = om.readValue(redeemResp.body(), AuthenticationTokensResponse.class);
            
            // 8 Prepare result
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("referenceNumber", init.referenceNumber);
            data.put("authenticationToken", init.authenticationToken.token);
            data.put("authenticationTokenValidUntil", init.authenticationToken.validUntil);
            result.data = data;
            result.success = true;
            
            // 9. Prepare context
            KsefContext ksefContext = new KsefContext();
            
            RuntimeContext runtime = new RuntimeContext();
            runtime.baseUrl = baseUrl;
            runtime.integrationMode = input.config.environment.equals("test") ? "TEST" : "PROD";
            runtime.mfPublicKeyContent = mfPublicKeyContent;
            
            Context context = new Context();
            context.nip = nip;
            
            Tokens tokenData = new Tokens();
            tokenData.accessToken = tokens.accessToken.token;
            tokenData.accessTokenValidUntil = tokens.accessToken.validUntil;
            tokenData.refreshToken = tokens.refreshToken.token;
            tokenData.refreshTokenValidUntil = tokens.refreshToken.validUntil;
            
            ksefContext.runtime = runtime;
            ksefContext.context = context;
            ksefContext.tokens = tokenData;
            
            result.context = ksefContext;
            
        } catch (Exception e) {
            result.success = false;
            result.error = e.getMessage();
        }
        
        result.duration_ms = System.currentTimeMillis() - startTime;
        return result;
    }
    
    // ============================================
    // RESZTA METOD POMOCNICZYCH
    // ============================================
    
    private static KeyMaterial loadPkcs12FromBase64(String base64Content, String password, String alias) throws Exception {
        if (base64Content == null || password == null) {
            throw new IllegalArgumentException("Missing certificate data or password");
        }
        
        byte[] p12Bytes = Base64.getDecoder().decode(base64Content);
        
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = new ByteArrayInputStream(p12Bytes)) {
            ks.load(in, password.toCharArray());
        }
        
        X509Certificate cert = (X509Certificate) ks.getCertificate(alias != null ? alias : "1");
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
        
        PrivateKey pk = (PrivateKey) ks.getKey(alias != null ? alias : "1", password.toCharArray());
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
    
    private static HttpClient buildMtlsClient(KeyMaterial keyMaterial, int connectSeconds) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        ks.setKeyEntry("key", keyMaterial.privateKey, "".toCharArray(), new java.security.cert.Certificate[]{keyMaterial.cert});
        
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "".toCharArray());
        
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(kmf.getKeyManagers(), null, null);
        
        return HttpClient.newBuilder()
            .sslContext(ssl)
            .connectTimeout(Duration.ofSeconds(connectSeconds))
            .version(HttpClient.Version.HTTP_1_1)
            .build();
    }
    
    private static String buildAuthTokenRequestXml(String challenge, String nip, String subjectIdentifierType, String baseUrl) {
		String domain = extractDomainFromBaseUrl(baseUrl);
		// + "<AuthTokenRequest xmlns=\"http://" + domain + "/auth/token/2.0\">"
		// + "<AuthTokenRequest xmlns=\"http://ksef.mf.gov.pl/auth/token/2.0\">"
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<AuthTokenRequest xmlns=\"http://ksef.mf.gov.pl/auth/token/2.0\">"
                + "<Challenge>" + escapeXml(challenge) + "</Challenge>"
                + "<ContextIdentifier><Nip>" + escapeXml(nip) + "</Nip></ContextIdentifier>"
                + "<SubjectIdentifierType>" + escapeXml(subjectIdentifierType) + "</SubjectIdentifierType>"
                + "</AuthTokenRequest>";
    }

	private static String extractDomainFromBaseUrl(String baseUrl) {
		try {
			URI uri = new URI(baseUrl);
			String host = uri.getHost();
			
			// Dla baseUrl: https://api-test.ksef.mf.gov.pl/api/v2
			// host = api-test.ksef.mf.gov.pl
			
			// Usuń prefixy jak api, api-test
			if (host.startsWith("api-")) {
				host = host.substring(4); // usuń "api-"
			} else if (host.startsWith("api.")) {
				host = host.substring(4); // usuń "api."
			}
			
			// host powinien być teraz: ksef.mf.gov.pl
			return host;
		} catch (Exception e) {
			// Fallback
			return "ksef.mf.gov.pl";
		}
	}
    
    private static String escapeXml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("'", "&apos;");
    }
    
    private static void validateJsonInput(KsefInput input) {
        if (input.config == null) throw new IllegalArgumentException("Missing 'config'");
        if (input.config.operation == null) throw new IllegalArgumentException("Missing 'config.operation'");
        if (input.credentials == null) throw new IllegalArgumentException("Missing 'credentials'");

		if (input.config.operation.equals("auth")) {
			if (input.config.environment == null && input.config.base_url == null) {
				throw new IllegalArgumentException("For auth operation, specify either 'config.environment' or 'config.base_url'");
			}
		}
        
        if (input.config.operation.equals("auth") && "certificate".equals(input.config.auth_type)) {
            if (input.credentials.auth_certificate == null) {
                throw new IllegalArgumentException("Missing 'credentials.auth_certificate'");
            }
            // SIGN cert nie jest wymagany dla auth!
        }
        
        if (input.credentials.nip == null) {
            throw new IllegalArgumentException("Missing 'credentials.nip'");
        }
    }
    
    private static void saveToFiles(KsefResult result, String outputDir) throws Exception {
        Path dir = Path.of(outputDir);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("result.json"), 
            om.writerWithDefaultPrettyPrinter().writeValueAsString(result), StandardCharsets.UTF_8);
        System.out.println("Artifacts saved to: " + dir.toAbsolutePath());
    }
    
    // ============================================
    // KLASY DTO
    // ============================================
    
    // AuthRuntimeContext - IDENTYCZNY z MainLegacy.java
	public static class AuthRuntimeContext {
		public Runtime runtime;
		public Context context;
		public Tokens tokens;
		
		public static class Runtime {
			public String baseUrl;
			public String integrationMode;
			public String mfPublicKeyPath;      // dla legacy mode (ścieżka)
			public String mfPublicKeyContent;   // dla JSON mode (zawartość PEM)
		}
		
		public static class Context {
			public String nip;
		}
		
		public static class Tokens {
			public String accessToken;
			public String accessTokenValidUntil;
			public String refreshToken;
			public String refreshTokenValidUntil;
		}
	}
    
    // JSON input classes
    static class Config {
        public String operation;
        public String environment;
        public String auth_type;
		public String base_url;
    }
    
    static class Credentials {
        public String auth_certificate; // base64 - do mTLS i XAdES
        public String auth_password;
        public String auth_alias;
        public String sign_certificate; // base64 - nieużywane w auth (tylko dla innych operacji)
        public String sign_password;
        public String sign_alias;
        public String mf_public_key; // PEM content
        public String nip;
        public String jet_api_key;
        public String jet_api_token;
    }
    
    static class InputContext {
        public Tokens tokens;
        public Session session;
        public String reference_number;
    }
    
    static class Params {
        public String invoice_xml;
        public String reference_number;
    }
    
    static class KsefInput {
        public Config config;
        public Credentials credentials;
        public InputContext context;
        public Params params;
    }
    
    // Result classes
    static class KsefResult {
        public boolean success;
        public String operation;
        public Object data;
        public KsefContext context;
        public String error;
        public long duration_ms;
    }
    
    static class KsefContext {
        public RuntimeContext runtime;
        public Context context;
        public Tokens tokens;
        public Session session;
    }
    
    static class RuntimeContext {
        public String baseUrl;
        public String integrationMode;
        public String mfPublicKeyPath;
        public String mfPublicKeyContent;
    }
    
    static class Context {
        public String nip;
    }
    
    static class Tokens {
        public String accessToken;
        public String accessTokenValidUntil;
        public String refreshToken;
        public String refreshTokenValidUntil;
    }
    
    static class Session {
        public String referenceNumber;
        public String sessionToken;
        public String validUntil;
    }
    
    // KSeF API DTOs
    static class AuthenticationInitResponse {
        public String referenceNumber;
        public TokenInfo authenticationToken;
    }
    
    static class AuthenticationOperationStatusResponse {
        public String startDate;
        public String authenticationMethod;
        public StatusInfo status;
        public Boolean isTokenRedeemed;
        public String lastTokenRefreshDate;
        public String refreshTokenValidUntil;
    }
    
    static class StatusInfo {
        public int code;
        public String description;
        public Object details;
    }
    
    static class AuthenticationTokensResponse {
        public TokenInfo accessToken;
        public TokenInfo refreshToken;
    }
    
    static class TokenInfo {
        public String token;
        public String validUntil;
    }
    
    static class KeyMaterial {
        final X509Certificate cert;
        final PrivateKey privateKey;
        KeyMaterial(X509Certificate cert, PrivateKey privateKey) {
            this.cert = cert;
            this.privateKey = privateKey;
        }
    }
    
    static class Args {
        final String configPath;
        final boolean jsonInput;
        final String outMode;
        final String outDir;
        final int pollIntervalMillis;
        final int pollTimeoutSeconds;
        
        private Args(String configPath, boolean jsonInput, String outMode, String outDir, 
                    int pollIntervalMillis, int pollTimeoutSeconds) {
            this.configPath = configPath;
            this.jsonInput = jsonInput;
            this.outMode = outMode;
            this.outDir = outDir;
            this.pollIntervalMillis = pollIntervalMillis;
            this.pollTimeoutSeconds = pollTimeoutSeconds;
        }
        
        static Args parse(String[] args) {
            if (args.length < 2 || (!"--json-input".equals(args[0]) && !"-c".equals(args[0]))) {
                System.err.println("Usage:");
                System.err.println("  Legacy: java -jar ksef-auth.jar -c config.yml [-out runtime|stdout|file]");
                System.err.println("  JSON:   java -jar ksef-auth.jar --json-input [-out runtime|stdout|file]");
                System.exit(1);
            }
            
            String configPath = null;
            boolean jsonInput = false;
            String outMode = "stdout";
            String outDir = "./build/artifacts";
            int pollMs = 500;
            int timeout = 120;
            
            for (int i = 0; i < args.length; i++) {
                if ("--json-input".equals(args[i])) {
                    jsonInput = true;
                } else if ("-c".equals(args[i]) && i + 1 < args.length) {
                    configPath = args[++i];
                } else if ("-out".equals(args[i]) && i + 1 < args.length) {
                    outMode = args[++i];
                } else if ("-dir".equals(args[i]) && i + 1 < args.length) {
                    outDir = args[++i];
                } else if ("-pollMs".equals(args[i]) && i + 1 < args.length) {
                    pollMs = Integer.parseInt(args[++i]);
                } else if ("-timeoutSec".equals(args[i]) && i + 1 < args.length) {
                    timeout = Integer.parseInt(args[++i]);
                }
            }
            
            return new Args(configPath, jsonInput, outMode, outDir, pollMs, timeout);
        }
    }
}
