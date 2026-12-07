package pl.ksef.session;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.annotation.JsonInclude;

import javax.crypto.Cipher;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import java.security.spec.MGF1ParameterSpec;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.time.Instant;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.ArrayList;

public class Session {

    private static final ObjectMapper OM = JsonMapper.builder()
            .findAndAddModules()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .serializationInclusion(JsonInclude.Include.NON_NULL)
            .build();
    
    // Pole do przechowywania klucza publicznego MF załadowanego z PEM w pamięci
    private static PublicKey mfPublicKeyFromMemory = null;
    
    // ==================== ODOO MODE ====================
    
    public static void main(String[] args) throws Exception {
        // Sprawdź czy to tryb Odoo (dane z stdin)
        if (isInputAvailable()) {
            runOdooMode();
        } 
        // Legacy mode (pliki)
        else if (args.length > 1 && "--runtime-file".equals(args[0])) {
            runLegacyMode(args);
        }
        // Domyślnie Odoo mode
        else {
            runOdooMode();
        }
    }
    
    private static boolean isInputAvailable() throws Exception {
        return System.in.available() > 0;
    }

	private static void runOdooMode() throws Exception {
		long startTime = System.currentTimeMillis();
		OdooOutput output = new OdooOutput();
		List<Path> tempFiles = new ArrayList<>();

		try {
			// 1. Wczytaj JSON z stdin
			String jsonInput = readStdin();
			System.err.println("Received input length: " + jsonInput.length());

			// 2. Spróbuj sparować jako AuthRuntimeContext (bezpośredni output z auth)
			AuthRuntimeContext authCtx = null;
			OdooInput odooInput = null;
			boolean isDirectAuthOutput = false;

			try {
				// Próba parsowania jako AuthRuntimeContext
				authCtx = OM.readValue(jsonInput, AuthRuntimeContext.class);
				
				// Sprawdź czy to faktycznie AuthRuntimeContext (ma wymagane pola)
				if (authCtx != null && authCtx.runtime != null && authCtx.tokens != null) {
					isDirectAuthOutput = true;
					System.err.println("INFO: Detected direct AuthRuntimeContext input (output from auth)");
					
					// Sprawdź czy mamy mfPublicKeyContent zamiast tylko ścieżki
					if (authCtx.runtime.mfPublicKeyContent != null && !authCtx.runtime.mfPublicKeyContent.trim().isEmpty()) {
						System.err.println("INFO: Using mfPublicKeyContent from AuthRuntimeContext");
						// Załaduj klucz publiczny z contentu
						mfPublicKeyFromMemory = loadMfPublicKeyFromPemString(authCtx.runtime.mfPublicKeyContent);
						authCtx.runtime.mfPublicKeyPath = "in_memory";
					} else if (authCtx.runtime.mfPublicKeyPath != null && !authCtx.runtime.mfPublicKeyPath.trim().isEmpty()) {
						System.err.println("INFO: Using mfPublicKeyPath from AuthRuntimeContext: " + authCtx.runtime.mfPublicKeyPath);
					} else {
						throw new IllegalArgumentException("AuthRuntimeContext must contain either mfPublicKeyContent or mfPublicKeyPath");
					}
				} else {
					// Nie jest to pełny AuthRuntimeContext
					authCtx = null;
					isDirectAuthOutput = false;
				}
			} catch (Exception e) {
				if (isDirectAuthOutput) {
					// Wejście to kontekst z auth, ale nie da się go użyć (np. zły klucz MF) –
					// zgłoś właściwą przyczynę zamiast próbować innego formatu.
					throw new IllegalArgumentException("Cannot load MF public key (runtime.mfPublicKeyContent): "
							+ e.getClass().getSimpleName() + ": " + e.getMessage(), e);
				}
				System.err.println("INFO: Input is not direct AuthRuntimeContext, trying OdooInput format");
				authCtx = null;
				isDirectAuthOutput = false;
			}

			OutputSessionRuntimeContext sessionCtx;

			if (isDirectAuthOutput && authCtx != null) {
				// 3a. Obsługa bezpośredniego outputu z auth (AuthRuntimeContext)
				System.err.println("Processing direct AuthRuntimeContext input");
				
				// Walidacja dla trybu bezpośredniego
				validateRuntimeContext(authCtx);
				
				// Wykonaj otwarcie sesji
				sessionCtx = executeOpenSession(authCtx);
				
			} else {
				// 3b. Obsługa formatu OdooInput (legacy/structured)
				System.err.println("Processing OdooInput format");
				
				odooInput = OM.readValue(jsonInput, OdooInput.class);
				System.err.println("Parsed OdooInput, operation: " + odooInput.operation);

				// Waliduj
				if (!"open_session".equals(odooInput.operation)) {
					throw new IllegalArgumentException("Invalid operation. Expected 'open_session'");
				}

				if (!validateOdooInput(odooInput)) {
					throw new IllegalArgumentException("Invalid OdooInput data");
				}

				// Wykonaj otwarcie sesji z OdooInput
				sessionCtx = openSessionFromOdooInput(odooInput, tempFiles);
			}

			// 4. Przygotuj odpowiedź w formacie Odoo
			output.success = true;
			output.data = Map.of(
				"referenceNumber", sessionCtx.session.referenceNumber,
				"validUntil", sessionCtx.session.validUntil,
				"timestamp", Instant.now().toString()
			);

			output.context = Map.of(
				"runtime", Map.of(
					"baseUrl", sessionCtx.runtime.baseUrl,
					"integrationMode", sessionCtx.runtime.integrationMode,
					"mfPublicKeyPath", sessionCtx.runtime.mfPublicKeyPath
				),
				"context", Map.of("nip", sessionCtx.context.nip),
				"session", Map.of(
					"referenceNumber", sessionCtx.session.referenceNumber,
					"validUntil", sessionCtx.session.validUntil
				),
				"encryptionDebug", Map.of(
					"aesKeyBase64", sessionCtx.encryptionDebug.aesKeyBase64,
					"ivBase64", sessionCtx.encryptionDebug.ivBase64
				),
				"tokens", Map.of(
					"accessToken", sessionCtx.tokens.accessToken,
					"accessTokenValidUntil", sessionCtx.tokens.accessTokenValidUntil,
					"refreshToken", sessionCtx.tokens.refreshToken,
					"refreshTokenValidUntil", sessionCtx.tokens.refreshTokenValidUntil
				)
			);

		} catch (Exception e) {
			output.success = false;
			output.error = e.getMessage();
			System.err.println("Error in Odoo mode: " + e.getMessage());
			e.printStackTrace();
			
			// Dla debugowania pokaż stack trace
			if (e.getCause() != null) {
				System.err.println("Caused by: " + e.getCause().getMessage());
				e.getCause().printStackTrace();
			}
		} finally {
			// Posprzątaj pliki tymczasowe
			cleanupTempFiles(tempFiles);
		}

		output.duration_ms = System.currentTimeMillis() - startTime;
		System.out.println(OM.writeValueAsString(output));
	}    

    
    // ==================== LEGACY MODE ====================
    
    private static void runLegacyMode(String[] args) throws Exception {
        // Oryginalna logika z plikiem runtime
        Path runtimeFile = parseArgs(args);
        AuthRuntimeContext ctx = loadAuthRuntimeContext(runtimeFile);
        validateRuntimeContext(ctx);
        
        OutputSessionRuntimeContext sessionCtx = executeOpenSession(ctx);
        
        // Output dla legacy mode (taki sam jak wcześniej)
        ObjectMapper om = new ObjectMapper();
        String sessionJson = om.writerWithDefaultPrettyPrinter().writeValueAsString(sessionCtx);
        System.out.println(sessionJson);
    }
    
    // ==================== WSPÓLNE METODY ====================
    
    private static String readStdin() throws Exception {
        try (InputStream is = System.in) {
            byte[] bytes = is.readAllBytes();
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }
    
    private static boolean validateOdooInput(OdooInput input) {
        return input != null && 
               input.config != null && 
               input.config.environment != null &&
               input.config.auth_type != null &&
               input.config.company_nip != null &&
               input.context != null;
    }
    
    private static OutputSessionRuntimeContext openSessionFromOdooInput(OdooInput input, List<Path> tempFiles) throws Exception {
        // 1. Przygotuj AuthRuntimeContext z input Odoo
        AuthRuntimeContext authCtx = new AuthRuntimeContext();
        
        // Runtime
        authCtx.runtime = new Runtime();
        //authCtx.runtime.baseUrl = getBaseUrl(input.config.environment);
		// base_url z inputu jeśli jest, inaczej fallback do domyślnego
		String baseUrl;
		if (input.config.base_url != null && !input.config.base_url.trim().isEmpty()) {
			baseUrl = input.config.base_url.trim();
			System.err.println("INFO: Using base_url from OdooInput: " + baseUrl);
		} else {
			baseUrl = getBaseUrl(input.config.environment);
			System.err.println("INFO: Using default base_url for environment: " + baseUrl);
		}

		// Normalizuj URL (usuń końcowy slash jeśli jest)
		if (baseUrl.endsWith("/")) {
			baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
		}

		authCtx.runtime.baseUrl = baseUrl;

        authCtx.runtime.integrationMode = input.config.environment.toUpperCase();
        
        // MF public key - z Base64 w polu mf_certificate_pem
        if (input.config.mf_certificate_pem != null && !input.config.mf_certificate_pem.trim().isEmpty()) {
            // Załaduj klucz publiczny z ciągu PEM do pamięci
            mfPublicKeyFromMemory = loadMfPublicKeyFromPemString(input.config.mf_certificate_pem);
            System.err.println("INFO: Loaded MF public key from PEM string in memory");
            authCtx.runtime.mfPublicKeyPath = "in_memory";
        } else {
            throw new IllegalArgumentException("MF certificate PEM is required in Odoo mode");
        }
        
        // Context
        authCtx.context = new Context();
        authCtx.context.nip = input.config.company_nip;
        
        // Tokens - z context z poprzedniej operacji auth
        authCtx.tokens = new Tokens();
        
        Map<String, Object> tokensFromContext = (Map<String, Object>) input.context.get("tokens");
        if (tokensFromContext != null) {
            authCtx.tokens.accessToken = (String) tokensFromContext.get("accessToken");
            authCtx.tokens.accessTokenValidUntil = (String) tokensFromContext.get("accessTokenValidUntil");
            authCtx.tokens.refreshToken = (String) tokensFromContext.get("refreshToken");
            authCtx.tokens.refreshTokenValidUntil = (String) tokensFromContext.get("refreshTokenValidUntil");
        }
        
        // 2. Waliduj (specjalna walidacja dla trybu Odoo)
        validateRuntimeContextForOdoo(authCtx);
        
        // 3. Wykonaj istniejącą logikę otwarcia sesji
        return executeOpenSession(authCtx);
    }
    
    private static OutputSessionRuntimeContext executeOpenSession(AuthRuntimeContext authCtx) throws Exception {
        // === ETAP 6: kryptografia sesji ===
        PublicKey mfPublicKey;
        
        // Ustal jaki klucz publiczny MF użyć
        if ("in_memory".equals(authCtx.runtime.mfPublicKeyPath)) {
            // Klucz załadowany z PEM w pamięci (tryb Odoo)
            if (mfPublicKeyFromMemory == null) {
                throw new IllegalStateException("MF public key not loaded in memory");
            }
            mfPublicKey = mfPublicKeyFromMemory;
            System.err.println("INFO: Using MF public key loaded from PEM in memory");
        } else if ("embedded".equals(authCtx.runtime.mfPublicKeyPath)) {
            // Embedded certyfikat (nieużywany w trybie Odoo)
            mfPublicKey = loadEmbeddedMfPublicKey();
            System.err.println("INFO: Using embedded MF public key");
        } else {
            // Legacy: z pliku
            mfPublicKey = loadMfPublicKey(Path.of(authCtx.runtime.mfPublicKeyPath));
            System.err.println("INFO: Using MF public key from file: " + authCtx.runtime.mfPublicKeyPath);
        }

        byte[] aesKey = new byte[32]; // AES-256
        byte[] iv = new byte[16];     // 128-bit IV
        SecureRandom sr = new SecureRandom();
        sr.nextBytes(aesKey);
        sr.nextBytes(iv);

        byte[] encryptedSymmetricKey;
        try {
            Cipher cipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
            OAEPParameterSpec spec = new OAEPParameterSpec(
                "SHA-256",
                "MGF1",
                MGF1ParameterSpec.SHA256,
                PSource.PSpecified.DEFAULT
            );
            cipher.init(Cipher.ENCRYPT_MODE, mfPublicKey, spec);
            encryptedSymmetricKey = cipher.doFinal(aesKey);

            System.err.println("INFO: Używam algorytmu RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
        } catch (Exception e) {
            System.err.println("BŁĄD przy szyfrowaniu : " + e.getMessage());
            throw e;
        }

        String b64EncryptedKey = Base64.getEncoder().encodeToString(encryptedSymmetricKey);
        String b64Iv = Base64.getEncoder().encodeToString(iv);
        String b64AesKey = Base64.getEncoder().encodeToString(aesKey);

        // Klucz AES i IV nie trafiają do stderr – moduł zapisuje stderr w logu komunikacji.
        
        // === ETAP 7: POST /sessions/online ===
        String url = normalizeBaseUrl(authCtx.runtime.baseUrl) + "/sessions/online";

        Map<String, Object> payload = new LinkedHashMap<>();
        Map<String, Object> formCode = new LinkedHashMap<>();
        formCode.put("systemCode", "FA (3)");
        formCode.put("schemaVersion", "1-0E");
        formCode.put("value", "FA");

        payload.put("formCode", formCode);

        Map<String, Object> encryptionPayload = new LinkedHashMap<>();
        encryptionPayload.put("encryptedSymmetricKey", b64EncryptedKey);
        encryptionPayload.put("initializationVector", b64Iv);
        
        payload.put("encryption", encryptionPayload);

        ObjectMapper om = new ObjectMapper();
        String jsonBody = om.writeValueAsString(payload);


        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + authCtx.tokens.accessToken)
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

        System.err.println("Open session: HTTP " + resp.statusCode());

        if (resp.statusCode() != 201) {
            // treść odpowiedzi tylko przy błędzie (opis błędu KSeF, bez tokenów)
            System.err.println("OPEN SESSION FAILED, response body: " + resp.body());
            throw new IllegalStateException("Open session failed: HTTP " + resp.statusCode());
        }

        OpenOnlineSessionResponse sessionResp = om.readValue(resp.body(), OpenOnlineSessionResponse.class);

        // WAŻNE: Sprawdź status sesji po otwarciu
        checkSessionStatus(authCtx.runtime.baseUrl, sessionResp.referenceNumber, authCtx.tokens.accessToken);

        // Build output JSON
        System.err.println("\n=== CREATING SESSION RUNTIME CONTEXT ===");
        
        // Tworzymy output
        OutputSessionRuntimeContext sessionCtx = new OutputSessionRuntimeContext();
        sessionCtx.runtime = new OutputSessionRuntimeContext.Runtime();
        sessionCtx.runtime.baseUrl = authCtx.runtime.baseUrl;
        sessionCtx.runtime.integrationMode = authCtx.runtime.integrationMode;
        sessionCtx.runtime.mfPublicKeyPath = authCtx.runtime.mfPublicKeyPath;
        
        sessionCtx.context = new OutputSessionRuntimeContext.Context();
        sessionCtx.context.nip = authCtx.context.nip;
        
        sessionCtx.session = new OutputSessionRuntimeContext.SessionData();
        sessionCtx.session.referenceNumber = sessionResp.referenceNumber;
        sessionCtx.session.validUntil = sessionResp.validUntil;
        
        // KLUCZOWA ZMIANA: Używamy encryptionDebug z AES Key i IV
        sessionCtx.encryptionDebug = new OutputSessionRuntimeContext.EncryptionDebug();
        sessionCtx.encryptionDebug.aesKeyBase64 = b64AesKey;  // To samo co wysłane!
        sessionCtx.encryptionDebug.ivBase64 = b64Iv;          // To samo co wysłane!
        
        sessionCtx.tokens = new OutputSessionRuntimeContext.Tokens();
        sessionCtx.tokens.accessToken = authCtx.tokens.accessToken;
        sessionCtx.tokens.accessTokenValidUntil = authCtx.tokens.accessTokenValidUntil;
        sessionCtx.tokens.refreshToken = authCtx.tokens.refreshToken;
        sessionCtx.tokens.refreshTokenValidUntil = authCtx.tokens.refreshTokenValidUntil;

        return sessionCtx;
    }
    
    private static PublicKey loadEmbeddedMfPublicKey() throws Exception {
        // Tutaj możesz załadować embedded certyfikat MF
        // Na razie rzucamy wyjątek - wymagana jest konfiguracja
        throw new IllegalArgumentException("MF certificate PEM is required in Odoo mode");
    }
    
    /**
     * Klucz publiczny MF z PEM. Przyjmuje obie postacie:
     *  - "-----BEGIN PUBLIC KEY-----" (SubjectPublicKeyInfo) – tak zapisuje go przycisk
     *    „Pobierz klucze” w module Odoo,
     *  - "-----BEGIN CERTIFICATE-----" (X.509).
     */
    static PublicKey loadMfPublicKeyFromPemString(String pemString) throws Exception {
        if (pemString.contains("-----BEGIN PUBLIC KEY-----")) {
            String b64 = pemString
                    .replace("-----BEGIN PUBLIC KEY-----", "")
                    .replace("-----END PUBLIC KEY-----", "")
                    .replaceAll("\\s", "");
            byte[] der = Base64.getDecoder().decode(b64);
            return java.security.KeyFactory.getInstance("RSA")
                    .generatePublic(new java.security.spec.X509EncodedKeySpec(der));
        }
        try (InputStream in = new ByteArrayInputStream(pemString.getBytes(StandardCharsets.UTF_8))) {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            X509Certificate cert = (X509Certificate) cf.generateCertificate(in);
            return cert.getPublicKey();
        }
    }
    
    private static void checkSessionStatus(String baseUrl, String sessionReferenceNumber, String accessToken) throws Exception {
        String url = normalizeBaseUrl(baseUrl) + "/sessions/" + sessionReferenceNumber;
        
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + accessToken)
                .GET()
                .build();
        
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        
        System.err.println("\n=== SESSION STATUS CHECK ===");
        System.err.println("HTTP Status: " + resp.statusCode());
        
        if (resp.statusCode() == 200) {
            ObjectMapper om = new ObjectMapper();
            Map<String, Object> statusResponse = om.readValue(resp.body(), Map.class);
            
            if (statusResponse.containsKey("status")) {
                Map<String, Object> status = (Map<String, Object>) statusResponse.get("status");
                Object code = status.get("code");
                
                if (code != null && code instanceof Number) {
                    int statusCode = ((Number) code).intValue();
                    
                    if (statusCode == 100) {
                        System.err.println("✓ Sesja otwarta (100) - gotowa do przyjmowania faktur");
                        return;
                    } else if (statusCode == 415) {
                        System.err.println("✗ BŁĄD: Sesja ma status 415 - problem z szyfrowaniem!");
                        System.err.println("   Przyczyna: KSeF nie może odszyfrować klucza AES");
                        System.err.println("   Rozwiązanie: Sprawdź czy używasz poprawnego certyfikatu MF");
                        throw new IllegalStateException("Session encryption error (415)");
                    } else {
                        System.err.println("? Nieznany status: " + statusCode);
                    }
                }
            }
            System.err.println("Full response: " + resp.body());
        } else {
            System.err.println("Nie udało się sprawdzić statusu: HTTP " + resp.statusCode());
        }
    }
    
    // ==================== METODY POMOCNICZE ====================
    
    private static String getBaseUrl(String environment) {
        return "test".equals(environment) 
            ? "https://api-test.ksef.mf.gov.pl/api/v2"
            : "https://api.ksef.mf.gov.pl/api/v2";
    }
    
    private static Path saveTempFile(String filename, byte[] content, List<Path> tempFiles) throws Exception {
        Path tempDir = Files.createTempDirectory("ksef_session_");
        Path filePath = tempDir.resolve(filename);
        Files.write(filePath, content);
        tempFiles.add(tempDir);
        tempFiles.add(filePath);
        return filePath;
    }
    
    private static void cleanupTempFiles(List<Path> tempFiles) {
        for (Path path : tempFiles) {
            try {
                if (Files.isDirectory(path)) {
                    // Usuń wszystkie pliki w katalogu
                    Files.list(path).forEach(subpath -> {
                        try { Files.deleteIfExists(subpath); } catch (Exception e) { /* ignore */ }
                    });
                }
                Files.deleteIfExists(path);
            } catch (Exception e) {
                // Ignore cleanup errors
                System.err.println("Warning: Could not delete temp file: " + path + " - " + e.getMessage());
            }
        }
    }
    
    private static String normalizeBaseUrl(String baseUrl) {
        if (baseUrl.endsWith("/")) return baseUrl.substring(0, baseUrl.length() - 1);
        return baseUrl;
    }
    
    // ==================== LEGACY MODE METHODS ====================
    
    static Path parseArgs(String[] args) {
        if (args.length < 2 || !"--runtime-file".equals(args[0])) {
            throw new IllegalArgumentException("Usage: --runtime-file <auth_runtime_context.json>");
        }
        return Path.of(args[1]);
    }

    static AuthRuntimeContext loadAuthRuntimeContext(Path file) throws Exception {
        if (!Files.exists(file)) {
            throw new IllegalArgumentException("runtime file not found: " + file);
        }
        ObjectMapper om = new ObjectMapper()
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        try (InputStream in = Files.newInputStream(file)) {
            return om.readValue(in, AuthRuntimeContext.class);
        }
    }

    static void validateRuntimeContext(AuthRuntimeContext ctx) {
        if (ctx == null) throw new IllegalStateException("AuthRuntimeContext is null");
        if (ctx.runtime == null) throw new IllegalStateException("runtime is null");
        if (isBlank(ctx.runtime.baseUrl)) throw new IllegalStateException("runtime.baseUrl is blank");
        if (isBlank(ctx.runtime.integrationMode)) throw new IllegalStateException("runtime.integrationMode is blank");
        if (isBlank(ctx.runtime.mfPublicKeyPath)) throw new IllegalStateException("runtime.mfPublicKeyPath is blank");
        
        // Sprawdź czy plik istnieje tylko jeśli nie jest to "in_memory" lub "embedded"
        if (!"in_memory".equals(ctx.runtime.mfPublicKeyPath) && 
            !"embedded".equals(ctx.runtime.mfPublicKeyPath) && 
            !Files.exists(Path.of(ctx.runtime.mfPublicKeyPath))) {
            throw new IllegalStateException("MF public key file not found: " + ctx.runtime.mfPublicKeyPath);
        }

        if (ctx.tokens == null) throw new IllegalStateException("tokens is null");
        if (isBlank(ctx.tokens.accessToken)) throw new IllegalStateException("tokens.accessToken is blank");

        OffsetDateTime now = OffsetDateTime.now();
        OffsetDateTime accessUntil = parseOffsetDateTime(ctx.tokens.accessTokenValidUntil, "tokens.accessTokenValidUntil");
        if (now.isAfter(accessUntil)) {
            throw new IllegalStateException("accessToken expired: " + ctx.tokens.accessTokenValidUntil);
        }
    }
    
    // Specjalna walidacja dla trybu Odoo
    static void validateRuntimeContextForOdoo(AuthRuntimeContext ctx) {
        if (ctx == null) throw new IllegalStateException("AuthRuntimeContext is null");
        if (ctx.runtime == null) throw new IllegalStateException("runtime is null");
        if (isBlank(ctx.runtime.baseUrl)) throw new IllegalStateException("runtime.baseUrl is blank");
        if (isBlank(ctx.runtime.integrationMode)) throw new IllegalStateException("runtime.integrationMode is blank");
        if (!"in_memory".equals(ctx.runtime.mfPublicKeyPath)) {
            throw new IllegalStateException("In Odoo mode, mfPublicKeyPath must be 'in_memory'");
        }

        if (ctx.tokens == null) throw new IllegalStateException("tokens is null");
        if (isBlank(ctx.tokens.accessToken)) throw new IllegalStateException("tokens.accessToken is blank");

        OffsetDateTime now = OffsetDateTime.now();
        OffsetDateTime accessUntil = parseOffsetDateTime(ctx.tokens.accessTokenValidUntil, "tokens.accessTokenValidUntil");
        if (now.isAfter(accessUntil)) {
            throw new IllegalStateException("accessToken expired: " + ctx.tokens.accessTokenValidUntil);
        }
    }

    static OffsetDateTime parseOffsetDateTime(String s, String fieldName) {
        if (isBlank(s)) throw new IllegalStateException(fieldName + " is blank");
        try {
            return OffsetDateTime.parse(s);
        } catch (DateTimeParseException e) {
            throw new IllegalStateException("Invalid datetime in " + fieldName + ": " + s, e);
        }
    }

    static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    static PublicKey loadMfPublicKey(Path pemOrCertPath) throws Exception {
        String content = Files.readString(pemOrCertPath, StandardCharsets.UTF_8);
        if (content.contains("-----BEGIN PUBLIC KEY-----")) {
            return loadMfPublicKeyFromPemString(content);
        }
        try (InputStream in = Files.newInputStream(pemOrCertPath)) {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            X509Certificate cert = (X509Certificate) cf.generateCertificate(in);
            return cert.getPublicKey();
        }
    }
    
    // ==================== DTO CLASSES ====================
    
    // DTO dla Odoo input/output (jak w Main.java)
    static class OdooInput {
        public String operation;
        public OdooConfig config;
        public Map<String, Object> context;
        public Map<String, Object> params;
        public Map<String, Object> metadata;
    }
    
    static class OdooConfig {
        public String environment;
		public String base_url;
        public String auth_type;
        public String jar_directory;
        public String mf_certificate_pem;
        public String company_nip;
        public String jet_api_key;
        public String jet_api_token;
        public String auth_certificate;
        public String auth_password;
        public String sign_certificate;
        public String sign_password;
    }
    
    static class OdooOutput {
        public boolean success = false;
        public String error;
        public Map<String, Object> data;
        public Map<String, Object> context;
        public long duration_ms;
    }
    
    // ==================== KLASY WEWNĘTRZNE DLA AuthRuntimeContext ====================
    
    // DTO dla AuthRuntimeContext (wejściowy - legacy mode)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class AuthRuntimeContext {
        public Runtime runtime;
        public Context context;
        public Tokens tokens;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Runtime {
        public String baseUrl;
        public String integrationMode;
        public String mfPublicKeyPath;
		public String mfPublicKeyContent;
        public Integer schemaVersion;

        public int schemaVersionOrDefault(int def) {
            return (schemaVersion == null) ? def : schemaVersion;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Context {
        public String nip;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Tokens {
        public String accessToken;
        public String accessTokenValidUntil;
        public String refreshToken;
        public String refreshTokenValidUntil;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class OpenOnlineSessionResponse {
        public String referenceNumber;
        public String validUntil;
    }
    
    // ==================== KLASY WEWNĘTRZNE DLA OutputSessionRuntimeContext ====================
    
    // DTO dla OutputSessionRuntimeContext (wyjściowy)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class OutputSessionRuntimeContext {
        public Runtime runtime;
        public Context context;
        public SessionData session;
        public EncryptionDebug encryptionDebug;
        public Tokens tokens;
        
        @JsonIgnoreProperties(ignoreUnknown = true)
        public static class Runtime {
            public String baseUrl;
            public String integrationMode;
            public String mfPublicKeyPath;
        }
        
        @JsonIgnoreProperties(ignoreUnknown = true)
        public static class Context {
            public String nip;
        }
        
        @JsonIgnoreProperties(ignoreUnknown = true)
        public static class SessionData {
            public String referenceNumber;
            public String validUntil;
        }
        
        @JsonIgnoreProperties(ignoreUnknown = true)
        public static class EncryptionDebug {
            public String aesKeyBase64;
            public String ivBase64;
        }
        
        @JsonIgnoreProperties(ignoreUnknown = true)
        public static class Tokens {
            public String accessToken;
            public String accessTokenValidUntil;
            public String refreshToken;
            public String refreshTokenValidUntil;
        }
    }
}
