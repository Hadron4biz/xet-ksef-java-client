package pl.ksef.invoice;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.annotation.JsonInclude;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import java.io.InputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.ArrayList;

public class Invoice {

    private static final ObjectMapper OM = JsonMapper.builder()
            .findAndAddModules()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .serializationInclusion(JsonInclude.Include.NON_NULL)
            .build();
    
    // =============================
    // MAIN
    // =============================
    public static void main(String[] args) throws Exception {
        // Sprawdź czy to tryb Odoo (dane z stdin)
        if (isInputAvailable()) {
            runOdooMode();
        } 
        // Legacy mode (pliki)
        else if (args.length >= 4 && "--session-runtime".equals(args[0]) && "--invoice".equals(args[2])) {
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
    
    // =============================
    // ODOO MODE
    // =============================
    private static void runOdooMode() throws Exception {
        long startTime = System.currentTimeMillis();
        OdooOutput output = new OdooOutput();
        
        try {
            // 1. Wczytaj JSON z stdin
            String jsonInput = readStdin();
            System.err.println("Invoice: Received input length: " + jsonInput.length());
            
            // 2. Auto-detect format
            InvoiceInput invoiceInput = null;
            OdooInput odooInput = null;
            boolean isDirectInput = false;
            
            try {
                // Spróbuj bezpośredniego formatu (InvoiceInput)
                invoiceInput = OM.readValue(jsonInput, InvoiceInput.class);
                if (invoiceInput != null && invoiceInput.invoice != null && 
                    invoiceInput.invoice.xmlBase64 != null && !invoiceInput.invoice.xmlBase64.trim().isEmpty()) {
                    isDirectInput = true;
                    System.err.println("Invoice: Detected direct InvoiceInput format");
                } else {
                    isDirectInput = false;
                }
            } catch (Exception e) {
                System.err.println("Invoice: Not direct InvoiceInput format, trying OdooInput");
                isDirectInput = false;
            }
            
            SessionRuntimeContext sessionCtx;
            byte[] invoiceXml;
            String fileName;
            
            if (isDirectInput) {
                // 3a. Format bezpośredni
                sessionCtx = convertToSessionRuntimeContext(invoiceInput);
                invoiceXml = Base64.getDecoder().decode(invoiceInput.invoice.xmlBase64);
                fileName = invoiceInput.invoice.fileName != null ? invoiceInput.invoice.fileName : "invoice.xml";
            } else {
                // 3b. Format Odoo (opakowany)
                odooInput = OM.readValue(jsonInput, OdooInput.class);
                System.err.println("Invoice: Parsed OdooInput, operation: " + odooInput.operation);
                
                if (!"send_invoice".equals(odooInput.operation)) {
                    throw new IllegalArgumentException("Invalid operation. Expected 'send_invoice'");
                }
                
                if (!validateOdooInput(odooInput)) {
                    throw new IllegalArgumentException("Invalid OdooInput data");
                }
                
                sessionCtx = convertOdooToSessionRuntimeContext(odooInput);
                
                // XML z Base64 w params
                Map<String, Object> params = odooInput.params != null ? odooInput.params : new LinkedHashMap<>();
                String xmlBase64 = (String) params.get("invoice_xml_base64");
                if (xmlBase64 == null || xmlBase64.trim().isEmpty()) {
                    throw new IllegalArgumentException("invoice_xml_base64 is required in params");
                }
                
                invoiceXml = Base64.getDecoder().decode(xmlBase64);
                fileName = (String) params.getOrDefault("file_name", "invoice.xml");
                
                // Debug info
                System.err.println("Invoice: Decoded XML size: " + invoiceXml.length + " bytes");
                System.err.println("Invoice: File name: " + fileName);
            }
            
            // 4. Waliduj
            validateContext(sessionCtx);
            
            // 5. Wykonaj szyfrowanie i wysyłkę
            Map<String, Object> result = processInvoice(sessionCtx, invoiceXml, fileName);
        
			// 6. Przygotuj odpowiedź Odoo
			output.success = true;
			output.data = result;

			// Uproszczona wersja - tylko pola które na pewno istnieją
			output.context = Map.of(
				"runtime", Map.of("baseUrl", sessionCtx.runtime.baseUrl),
				"context", Map.of(),  // puste, bo nie mamy context
				"session", Map.of(
					"referenceNumber", sessionCtx.session.referenceNumber,
					"validUntil", sessionCtx.session.validUntil != null ? 
						         sessionCtx.session.validUntil : ""
				),
				"encryptionDebug", Map.of(
					"aesKeyBase64", sessionCtx.encryptionDebug.aesKeyBase64,
					"ivBase64", sessionCtx.encryptionDebug.ivBase64
				),
				"tokens", Map.of(
					"accessToken", sessionCtx.tokens.accessToken,
					"accessTokenValidUntil", sessionCtx.tokens.accessTokenValidUntil != null ?
						                   sessionCtx.tokens.accessTokenValidUntil : "",
					"refreshToken", sessionCtx.tokens.refreshToken != null ?
						           sessionCtx.tokens.refreshToken : "",
					"refreshTokenValidUntil", sessionCtx.tokens.refreshTokenValidUntil != null ?
						                     sessionCtx.tokens.refreshTokenValidUntil : ""
				),
				"invoice", Map.of(
					"referenceNumber", result.get("invoiceReferenceNumber"),
					"hashSHA256", result.get("hashSHA256"),
					"fileName", fileName,
					"timestamp", Instant.now().toString()
				)
			);
            // 6. Przygotuj odpowiedź Odoo
        } catch (Exception e) {
            output.success = false;
            output.error = e.getMessage();
            System.err.println("Error in Invoice Odoo mode: " + e.getMessage());
            e.printStackTrace();
            
            // Dla debugowania
            if (e.getCause() != null) {
                System.err.println("Caused by: " + e.getCause().getMessage());
            }
        }
        
        output.duration_ms = System.currentTimeMillis() - startTime;
        System.out.println(OM.writeValueAsString(output));
    }
    
    private static String readStdin() throws Exception {
        try (InputStream is = System.in) {
            byte[] bytes = is.readAllBytes();
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }
    
    private static boolean validateOdooInput(OdooInput input) {
        return input != null && 
               input.operation != null &&
               input.config != null && 
               input.config.environment != null &&
               input.config.company_nip != null;
    }
    
    // =============================
    // LEGACY MODE
    // =============================
    private static void runLegacyMode(String[] args) throws Exception {
        Args a = Args.parse(args);
        SessionRuntimeContext ctx = loadSessionRuntimeContext(a.sessionRuntime);
        validateContext(ctx);

        byte[] invoiceXml = Files.readAllBytes(a.invoiceFile);
        String fileName = a.invoiceFile.getFileName().toString();
        
        Map<String, Object> result = processInvoice(ctx, invoiceXml, fileName);
        
        // Output dla legacy mode
        ObjectMapper om = new ObjectMapper();
        System.out.println(om.writerWithDefaultPrettyPrinter().writeValueAsString(result));
    }
    
    // =============================
    // COMMON PROCESSING
    // =============================
    private static Map<String, Object> processInvoice(SessionRuntimeContext ctx, byte[] invoiceXml, String fileName) throws Exception {
        // --- AES encryption ---
        byte[] encryptedInvoice = encryptAesCbc(
                invoiceXml,
                ctx.encryptionDebug.getAesKeyBytes(),
                ctx.encryptionDebug.getIvBytes()
        );

        String b64EncryptedInvoice = Base64.getEncoder().encodeToString(encryptedInvoice);
        
        // Oblicz hashe i rozmiary
        String invoiceHash = sha256Base64(invoiceXml);
        int invoiceSize = invoiceXml.length;
        String encryptedInvoiceHash = sha256Base64(encryptedInvoice);
        int encryptedInvoiceSize = encryptedInvoice.length;

        // DEBUG
        System.err.println("=== DEBUG: Invoice hashes ===");
        System.err.println("Original invoice hash (Base64): " + invoiceHash);
        System.err.println("Original invoice size: " + invoiceSize + " bytes");
        System.err.println("Encrypted invoice hash (Base64): " + encryptedInvoiceHash);
        System.err.println("Encrypted invoice size: " + encryptedInvoiceSize + " bytes");
        System.err.println("File name: " + fileName);

        // --- POST /sessions/online/{ref}/invoices ---
        String url = normalizeBaseUrl(ctx.runtime.baseUrl)
                + "/sessions/online/"
                + ctx.session.referenceNumber
                + "/invoices";

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("invoiceHash", invoiceHash);
        payload.put("invoiceSize", invoiceSize);
        payload.put("encryptedInvoiceHash", encryptedInvoiceHash);
        payload.put("encryptedInvoiceSize", encryptedInvoiceSize);
        payload.put("encryptedInvoiceContent", b64EncryptedInvoice);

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
                .header("Authorization", "Bearer " + ctx.tokens.accessToken)
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> resp =
                http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

        System.err.println("Send invoice: HTTP " + resp.statusCode());

        if (resp.statusCode() != 201 && resp.statusCode() != 202) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("httpStatus", resp.statusCode());
            err.put("body", resp.body());
            err.put("error", "Failed to send invoice");
            throw new RuntimeException("Invoice submission failed: HTTP " + resp.statusCode() + "\n" + resp.body());
        }

        Map<?, ?> apiResp = om.readValue(resp.body(), Map.class);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sessionReferenceNumber", ctx.session.referenceNumber);
        out.put("invoiceReferenceNumber", apiResp.get("referenceNumber"));
        out.put("hashSHA256", invoiceHash);
        out.put("fileName", fileName);
        out.put("timestamp", Instant.now().toString());

        return out;
    }
    
    // =============================
    // CONVERSION METHODS
    // =============================
    private static SessionRuntimeContext convertToSessionRuntimeContext(InvoiceInput input) {
        SessionRuntimeContext ctx = new SessionRuntimeContext();
        
        ctx.runtime = new Runtime();
        ctx.runtime.baseUrl = input.runtime.baseUrl;
        
        ctx.session = new Session();
        ctx.session.referenceNumber = input.session.referenceNumber;
        ctx.session.validUntil = input.session.validUntil;
        
        ctx.encryptionDebug = new EncryptionDebug();
        ctx.encryptionDebug.aesKeyBase64 = input.encryptionDebug.aesKeyBase64;
        ctx.encryptionDebug.ivBase64 = input.encryptionDebug.ivBase64;
        
        ctx.tokens = new Tokens();
        ctx.tokens.accessToken = input.tokens.accessToken;
        ctx.tokens.accessTokenValidUntil = input.tokens.accessTokenValidUntil;
        ctx.tokens.refreshToken = input.tokens.refreshToken;
        ctx.tokens.refreshTokenValidUntil = input.tokens.refreshTokenValidUntil;
        
        return ctx;
    }
    
	private static SessionRuntimeContext convertOdooToSessionRuntimeContext(OdooInput odooInput) {
		// Zakładamy, że context z Odoo zawiera output z Session.java
		Map<String, Object> outerContext = odooInput.context != null ? odooInput.context : new LinkedHashMap<>();
		
		// DEBUG: wypisz dostępne klucze
		System.err.println("Invoice: Outer context keys: " + outerContext.keySet());
		
		// Pobierz wewnętrzny context (gdzie są runtime, session, etc.)
		Map<String, Object> context = (Map<String, Object>) outerContext.get("context");
		if (context == null) {
			// Jeśli nie ma nested context, może outerContext JEST już contextem
			if (outerContext.containsKey("runtime") || outerContext.containsKey("session")) {
				context = outerContext;
				System.err.println("Invoice: Using outer context as context (flat structure)");
			} else {
				System.err.println("Invoice: Available outer keys: " + outerContext.keySet());
				throw new IllegalArgumentException("context.context not found in input");
			}
		} else {
			System.err.println("Invoice: Found nested context structure");
			System.err.println("Invoice: Inner context keys: " + context.keySet());
		}
		
		SessionRuntimeContext ctx = new SessionRuntimeContext();
		
		// Runtime
		Map<String, Object> runtimeMap = (Map<String, Object>) context.get("runtime");
		if (runtimeMap != null) {
			ctx.runtime = new Runtime();
			ctx.runtime.baseUrl = (String) runtimeMap.get("baseUrl");
			System.err.println("Invoice: Runtime baseUrl: " + ctx.runtime.baseUrl);
		} else {
			System.err.println("Invoice: runtime not found in context. Available keys: " + context.keySet());
			throw new IllegalArgumentException("runtime not found in context");
		}
		
		// Session
		Map<String, Object> sessionMap = (Map<String, Object>) context.get("session");
		if (sessionMap != null) {
			ctx.session = new Session();
			ctx.session.referenceNumber = (String) sessionMap.get("referenceNumber");
			ctx.session.validUntil = (String) sessionMap.get("validUntil");
			System.err.println("Invoice: Session referenceNumber: " + ctx.session.referenceNumber);
		} else {
			throw new IllegalArgumentException("session not found in context");
		}
		
		// EncryptionDebug
		Map<String, Object> encryptionDebugMap = (Map<String, Object>) context.get("encryptionDebug");
		if (encryptionDebugMap != null) {
			ctx.encryptionDebug = new EncryptionDebug();
			ctx.encryptionDebug.aesKeyBase64 = (String) encryptionDebugMap.get("aesKeyBase64");
			ctx.encryptionDebug.ivBase64 = (String) encryptionDebugMap.get("ivBase64");
			// bez fragmentu klucza AES w stderr
			System.err.println("Invoice: EncryptionDebug found, aesKeyBase64 present: "
							  + (ctx.encryptionDebug.aesKeyBase64 != null));
		} else {
			throw new IllegalArgumentException("encryptionDebug not found in context");
		}
		
		// Tokens
		Map<String, Object> tokensMap = (Map<String, Object>) context.get("tokens");
		if (tokensMap != null) {
			ctx.tokens = new Tokens();
			ctx.tokens.accessToken = (String) tokensMap.get("accessToken");
			ctx.tokens.accessTokenValidUntil = (String) tokensMap.get("accessTokenValidUntil");
			ctx.tokens.refreshToken = (String) tokensMap.get("refreshToken");
			ctx.tokens.refreshTokenValidUntil = (String) tokensMap.get("refreshTokenValidUntil");
			System.err.println("Invoice: Tokens found, accessToken present: " + 
							  (ctx.tokens.accessToken != null));
		} else {
			throw new IllegalArgumentException("tokens not found in context");
		}
		
		return ctx;
	}
    
    // =============================
    // CRYPTO
    // =============================
    static byte[] encryptAesCbc(byte[] data, byte[] key, byte[] iv) throws Exception {
        Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
        c.init(
                Cipher.ENCRYPT_MODE,
                new SecretKeySpec(key, "AES"),
                new IvParameterSpec(iv)
        );
        return c.doFinal(data);
    }

    static String sha256Base64(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(data);
        return Base64.getEncoder().encodeToString(digest);
    }

    static String sha256Hex(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    // =============================
    // CONTEXT (LEGACY)
    // =============================
    static SessionRuntimeContext loadSessionRuntimeContext(Path p) throws IOException {
        ObjectMapper om = new ObjectMapper();
        return om.readValue(Files.newInputStream(p), SessionRuntimeContext.class);
    }

    static void validateContext(SessionRuntimeContext ctx) {
        if (ctx == null
                || ctx.runtime == null
                || ctx.runtime.baseUrl == null
                || ctx.session == null
                || ctx.session.referenceNumber == null
                || ctx.encryptionDebug == null
                || ctx.encryptionDebug.aesKeyBase64 == null
                || ctx.encryptionDebug.ivBase64 == null
                || ctx.tokens == null
                || ctx.tokens.accessToken == null) {
            throw new IllegalStateException("Invalid session runtime context");
        }
    }

    static String normalizeBaseUrl(String u) {
        if (u == null) return "";
        return u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
    }

    // =============================
    // ARGS (LEGACY)
    // =============================
    static class Args {
        Path sessionRuntime;
        Path invoiceFile;

        static Args parse(String[] args) {
            Args a = new Args();
            for (int i = 0; i < args.length; i++) {
                if ("--session-runtime".equals(args[i])) {
                    a.sessionRuntime = Path.of(args[++i]);
                } else if ("--invoice".equals(args[i])) {
                    a.invoiceFile = Path.of(args[++i]);
                }
            }
            if (a.sessionRuntime == null || a.invoiceFile == null) {
                throw new IllegalArgumentException(
                        "Usage: --session-runtime <file> --invoice <file>"
                );
            }
            return a;
        }
    }
    
    // =============================
    // DTO CLASSES
    // =============================
    
    // DTO dla Odoo input/output (jak w Main.java i Session.java)
    static class OdooInput {
        public String operation;
        public OdooConfig config;
        public Map<String, Object> context;
        public Map<String, Object> params;
        public Map<String, Object> metadata;
    }
    
    static class OdooConfig {
        public String environment;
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
		public String base_url;
    }
    
    static class OdooOutput {
        public boolean success = false;
        public String error;
        public Map<String, Object> data;
        public Map<String, Object> context;
        public long duration_ms;
    }
    
    // DTO dla bezpośredniego inputu (InvoiceInput)
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class InvoiceInput {
        public Runtime runtime;
        public Session session;
        public EncryptionDebug encryptionDebug;
        public Tokens tokens;
        public InvoiceData invoice;
    }
    
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class InvoiceData {
        public String xmlBase64;
        public String format;
        public String schemaVersion;
        public String fileName;
    }
    
    // DTO dla SessionRuntimeContext (LEGACY)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SessionRuntimeContext {
        public Runtime runtime;
        public Session session;
        public EncryptionDebug encryptionDebug;
        public Tokens tokens;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class EncryptionDebug {
        public String aesKeyBase64;
        public String ivBase64;
        
        public byte[] getAesKeyBytes() {
            return Base64.getDecoder().decode(this.aesKeyBase64);
        }
        
        public byte[] getIvBytes() {
            return Base64.getDecoder().decode(this.ivBase64);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Runtime {
        public String baseUrl;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Session {
        public String referenceNumber;
        public String validUntil;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Tokens {
        public String accessToken;
        public String accessTokenValidUntil;
        public String refreshToken;
        public String refreshTokenValidUntil;
    }
}
