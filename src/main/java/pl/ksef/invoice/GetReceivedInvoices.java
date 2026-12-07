package pl.ksef.invoice;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

public class GetReceivedInvoices {
    
    private static final ObjectMapper OM = JsonMapper.builder()
            .findAndAddModules()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .serializationInclusion(JsonInclude.Include.NON_NULL)
            .build();
    
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build();
    
    // ==================== ODOO MODE ====================
    
    public static void main(String[] args) throws Exception {
        // Moduł Odoo wywołuje z --json-input i podaje dane na stdin. Nie polegamy na
        // System.in.available() – dane mogą jeszcze nie dotrzeć, a wtedy wybrany byłby tryb legacy.
        if (java.util.Arrays.asList(args).contains("--json-input")) {
            runOdooMode();
        }
        // Sprawdź czy to tryb Odoo (dane z stdin)
        else if (isInputAvailable()) {
            runOdooMode();
        } 
        // Legacy mode (argumenty wiersza poleceń)
        else if (args.length > 0 && !isInputAvailable()) {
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
        
        try {
            // 1. Wczytaj JSON z stdin
            String jsonInput = readStdin();
            System.err.println("[Odoo Mode] Received input length: " + jsonInput.length());
            
            // 2. Parsuj jako OdooInput
            OdooInput input = OM.readValue(jsonInput, OdooInput.class);
            System.err.println("[Odoo Mode] Parsed input, operation: " + input.operation);
            
            // Walidacja
            if (!"import_invoices".equals(input.operation)) {
                throw new IllegalArgumentException("Invalid operation. Expected 'import_invoices'");
            }
            
            if (!validateOdooInput(input)) {
                throw new IllegalArgumentException("Invalid OdooInput data");
            }
            
            // 3. Wykonaj operację
            Map<String, Object> result = executeImportInvoicesFromOdoo(input);
            
            // 4. Przygotuj odpowiedź w formacie Odoo
            output.success = true;
            output.data = result;
            
            // Kontekst dla następnych operacji
            Map<String, Object> context = new LinkedHashMap<>();
            context.put("operation", "import_invoices");
            context.put("timestamp", OffsetDateTime.now().toString());
            context.put("mode", result.get("mode"));
            
            if (result.containsKey("invoiceCount")) {
                context.put("invoiceCount", result.get("invoiceCount"));
            }
            if (result.containsKey("ksefNumber")) {
                context.put("ksefNumber", result.get("ksefNumber"));
            }
            
            // Dodaj zaktualizowane tokeny do kontekstu
            if (result.containsKey("tokens")) {
                context.put("tokens", result.get("tokens"));
            }
            
            output.context = context;
            
        } catch (Exception e) {
            output.success = false;
            output.error = e.getMessage();
            System.err.println("[Odoo Mode] Error: " + e.getMessage());
            e.printStackTrace();
        }
        
        output.duration_ms = System.currentTimeMillis() - startTime;
        System.out.println(OM.writeValueAsString(output));
    }
    
    // ==================== LEGACY MODE ====================
    
    private static void runLegacyMode(String[] args) throws Exception {
        System.err.println("[Legacy Mode] Starting with command-line arguments");
        
        // Parse arguments
        Path sessionFile = null;
        String outputFile = null;
        String downloadDir = null;
        String ksefNumber = null;
        int daysBack = 30;
        int pageSize = 50;
        boolean downloadAll = false;
        
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--session-runtime":
                    sessionFile = Path.of(args[++i]);
                    break;
                case "--output":
                    outputFile = args[++i];
                    break;
                case "--days":
                    daysBack = Integer.parseInt(args[++i]);
                    break;
                case "--page-size":
                    pageSize = Integer.parseInt(args[++i]);
                    break;
                case "--download":
                    downloadDir = args[++i];
                    break;
                case "--download-all":
                    downloadAll = true;
                    if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                        downloadDir = args[++i];
                    } else {
                        downloadDir = "./downloads";
                    }
                    break;
                case "--ksef-number":
                    ksefNumber = args[++i];
                    break;
            }
        }
        
        if (sessionFile == null) {
            throw new IllegalArgumentException("Missing --session-runtime parameter");
        }
        
        // Load session context
        SessionRuntimeContext ctx = loadSessionContext(sessionFile);
        
        // Check and refresh token if needed
        if (!isTokenValid(ctx.tokens.accessTokenValidUntil)) {
            System.err.println("⚠️ Token expired. Refreshing...");
            ctx = refreshTokens(ctx);
        }
        
        Map<String, Object> result;
        
        if (ksefNumber != null) {
            // ========== TRYB 1: POJEDYNCZY DOKUMENT ==========
            System.err.println("=== DOWNLOADING SINGLE INVOICE ===");
            System.err.println("KSeF Number: " + ksefNumber);
            
            byte[] invoiceXml = getInvoiceByKsefNumber(
                ctx.runtime.baseUrl, 
                ctx.tokens.accessToken, 
                ksefNumber
            );
            
            result = new LinkedHashMap<>();
            result.put("mode", "single_document");
            result.put("status", "SUCCESS");
            result.put("ksefNumber", ksefNumber);
            result.put("invoiceSize", invoiceXml.length);
            
            // Zapisz do pliku jeśli podano katalog
            if (downloadDir != null) {
                Path dir = Path.of(downloadDir);
                Files.createDirectories(dir);
                
                String fileName = sanitizeFileName(ksefNumber) + ".xml";
                Path filePath = dir.resolve(fileName);
                
                Files.write(filePath, invoiceXml);
                result.put("savedTo", filePath.toString());
                System.err.println("✅ Invoice saved to: " + filePath);
            }
            
            // Zwróć również jako Base64
            String invoiceBase64 = Base64.getEncoder().encodeToString(invoiceXml);
            result.put("invoiceXmlBase64", invoiceBase64);
            
        } else {
            // ========== TRYB 2: LISTA DOKUMENTÓW ==========
            System.err.println("=== QUERYING RECEIVED INVOICES LIST ===");
            System.err.println("Date range: last " + daysBack + " days");
            System.err.println("Page size: " + pageSize);
            
            List<Map<String, Object>> allInvoices = queryReceivedInvoices(
                ctx.runtime.baseUrl, 
                ctx.tokens.accessToken, 
                daysBack, 
                pageSize
            );
            
            // Prepare result
            result = new LinkedHashMap<>();
            result.put("mode", "document_list");
            result.put("status", "SUCCESS");
            result.put("invoiceCount", allInvoices.size());
            result.put("queryDateRange", daysBack + " days back");
            result.put("invoices", allInvoices);
            
            // Pobierz pełne faktury jeśli requested
            if (downloadAll && allInvoices.size() > 0) {
                System.err.println("=== DOWNLOADING ALL INVOICES ===");
                List<Map<String, Object>> downloadResults = downloadAllInvoices(ctx, allInvoices, downloadDir);
                result.put("downloadResults", downloadResults);
                result.put("downloadCount", downloadResults.size());
            }
            
            // Save to file if requested
            if (outputFile != null) {
                Map<String, Object> fileOutput = new LinkedHashMap<>();
                fileOutput.put("queryTimestamp", OffsetDateTime.now().toString());
                fileOutput.put("nip", ctx.context != null ? ctx.context.nip : "UNKNOWN");
                fileOutput.put("mode", "document_list");
                fileOutput.put("invoiceCount", allInvoices.size());
                fileOutput.put("invoices", allInvoices);
                
                Files.writeString(
                    Path.of(outputFile),
                    OM.writerWithDefaultPrettyPrinter().writeValueAsString(fileOutput),
                    StandardCharsets.UTF_8
                );
                
                result.put("outputFile", outputFile);
                System.err.println("✅ Metadata saved to: " + outputFile);
            }
        }
        
        // Output result
        System.out.println(OM.writerWithDefaultPrettyPrinter().writeValueAsString(result));
    }
    
    // ==================== WSPÓLNE METODY ====================
    
    private static String readStdin() throws Exception {
        try (java.io.InputStream is = System.in) {
            byte[] bytes = is.readAllBytes();
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }
    
    private static boolean validateOdooInput(OdooInput input) {
        return input != null && 
               input.config != null && 
               input.config.environment != null &&
               input.config.auth_type != null &&
               input.context != null;
    }
    
    private static Map<String, Object> executeImportInvoicesFromOdoo(OdooInput input) throws Exception {
        // 1. Przygotuj SessionRuntimeContext z input Odoo
        SessionRuntimeContext ctx = new SessionRuntimeContext();
        
        // Runtime
        ctx.runtime = new SessionRuntimeContext.Runtime();
		String baseUrl = resolveBaseUrl(input, input.context);
		ctx.runtime.baseUrl = baseUrl;
        //ctx.runtime.baseUrl = getBaseUrl(input.config.environment);
        
        // Context
        ctx.context = new SessionRuntimeContext.Context();
        ctx.context.nip = input.config.company_nip;
        
        // Tokens - z context z poprzedniej operacji auth
        ctx.tokens = new SessionRuntimeContext.Tokens();
        
        Map<String, Object> tokensFromContext = (Map<String, Object>) input.context.get("tokens");
        if (tokensFromContext != null) {
            ctx.tokens.accessToken = (String) tokensFromContext.get("accessToken");
            ctx.tokens.accessTokenValidUntil = (String) tokensFromContext.get("accessTokenValidUntil");
            ctx.tokens.refreshToken = (String) tokensFromContext.get("refreshToken");
            ctx.tokens.refreshTokenValidUntil = (String) tokensFromContext.get("refreshTokenValidUntil");
        }
        
        // Sprawdź tokeny
        if (ctx.tokens.accessToken == null || ctx.tokens.accessToken.trim().isEmpty()) {
            throw new IllegalStateException("Missing access token");
        }
        
        if (!isTokenValid(ctx.tokens.accessTokenValidUntil)) {
            System.err.println("⚠️ Token expired. Attempting refresh...");
            if (ctx.tokens.refreshToken != null) {
                ctx = refreshTokens(ctx);
                System.err.println("✅ Token refreshed successfully");
            } else {
                throw new IllegalStateException("Access token expired and no refresh token available");
            }
        }
        
        // 2. Pobierz parametry z Odoo input
        Map<String, Object> params = input.params != null ? input.params : new HashMap<>();
        String ksefNumber = (String) params.get("ksef_number");
        Integer daysBack = (Integer) params.getOrDefault("days_back", 30);
        Integer pageSize = (Integer) params.getOrDefault("page_size", 50);
        Boolean downloadAll = (Boolean) params.getOrDefault("download_all", false);
        String downloadDir = (String) params.get("download_dir");
        
        Map<String, Object> result = new LinkedHashMap<>();
        
        if (ksefNumber != null && !ksefNumber.trim().isEmpty()) {
            // ========== TRYB 1: POJEDYNCZY DOKUMENT ==========
            System.err.println("[Odoo Mode] Downloading single document by KSeF number: " + ksefNumber);
            
            byte[] invoiceXml = getInvoiceByKsefNumber(
                ctx.runtime.baseUrl, 
                ctx.tokens.accessToken, 
                ksefNumber
            );
            
            result.put("mode", "single_document");
            result.put("ksefNumber", ksefNumber);
            result.put("invoiceSize", invoiceXml.length);
            result.put("status", "SUCCESS");
            
            // Zapisz jako Base64 w odpowiedzi (do Odoo)
            String invoiceBase64 = Base64.getEncoder().encodeToString(invoiceXml);
            result.put("invoiceXmlBase64", invoiceBase64);
            
            // Dodaj informacje o formacie XML
            String xmlStr = new String(invoiceXml, StandardCharsets.UTF_8);
            boolean hasXmlDeclaration = xmlStr.trim().startsWith("<?xml");
            result.put("xmlValid", hasXmlDeclaration);
            
            // Jeśli podano download_dir, zapisz też do pliku
            if (downloadDir != null && !downloadDir.trim().isEmpty()) {
                Path dir = Path.of(downloadDir);
                Files.createDirectories(dir);
                
                String fileName = sanitizeFileName(ksefNumber) + ".xml";
                Path filePath = dir.resolve(fileName);
                Files.write(filePath, invoiceXml);
                
                result.put("savedTo", filePath.toString());
                System.err.println("✅ Document saved to: " + filePath);
            }
            
            System.err.println("✅ Single document downloaded successfully");
            
        } else {
            // ========== TRYB 2: LISTA DOKUMENTÓW ==========
            System.err.println("[Odoo Mode] Querying document list (last " + daysBack + " days)");
            
            List<Map<String, Object>> allInvoices = queryReceivedInvoices(
                ctx.runtime.baseUrl, 
                ctx.tokens.accessToken, 
                daysBack, 
                pageSize
            );
            
            result.put("mode", "document_list");
            result.put("invoiceCount", allInvoices.size());
            result.put("queryDateRange", daysBack + " days back");
            result.put("status", "SUCCESS");
            
            // Przygotuj uproszczoną listę dla Odoo
            List<Map<String, Object>> simplifiedInvoices = new ArrayList<>();
            for (Map<String, Object> invoice : allInvoices) {
                Map<String, Object> simplified = new LinkedHashMap<>();
                simplified.put("ksefNumber", invoice.get("ksefNumber"));
                simplified.put("invoiceNumber", invoice.get("invoiceNumber"));
                simplified.put("invoicingDate", invoice.get("invoicingDate"));
                simplified.put("issueDate", invoice.get("issueDate"));
                
                // Informacje o kontrahencie
                if (invoice.containsKey("subjectBy")) {
                    Map<String, Object> subjectBy = (Map<String, Object>) invoice.get("subjectBy");
                    simplified.put("subjectBy", subjectBy);
                }
                
                // Status faktury
                if (invoice.containsKey("processingStatus")) {
                    simplified.put("processingStatus", invoice.get("processingStatus"));
                }
                
                simplifiedInvoices.add(simplified);
            }
            result.put("invoices", simplifiedInvoices);
            
            // Pobierz pełne faktury jeśli requested
            if (Boolean.TRUE.equals(downloadAll) && allInvoices.size() > 0) {
                String actualDownloadDir = downloadDir != null ? downloadDir : "./invoices_download";
                System.err.println("[Odoo Mode] Downloading all documents to: " + actualDownloadDir);
                
                List<Map<String, Object>> downloadResults = downloadAllInvoices(ctx, allInvoices, actualDownloadDir);
                
                // Statystyki pobierania
                long successCount = downloadResults.stream()
                    .filter(r -> "SUCCESS".equals(r.get("status")))
                    .count();
                long errorCount = downloadResults.stream()
                    .filter(r -> "ERROR".equals(r.get("status")))
                    .count();
                
                result.put("downloadResults", downloadResults);
                result.put("downloadCount", downloadResults.size());
                result.put("successCount", successCount);
                result.put("errorCount", errorCount);
                
                System.err.println("✅ Downloaded " + successCount + " documents (" + errorCount + " errors)");
            }
        }
        
        // 3. Dodaj informacje o tokenach (zaktualizowane jeśli refresh)
        Map<String, Object> updatedTokens = new LinkedHashMap<>();
        updatedTokens.put("accessToken", ctx.tokens.accessToken);
        updatedTokens.put("accessTokenValidUntil", ctx.tokens.accessTokenValidUntil);
        updatedTokens.put("refreshToken", ctx.tokens.refreshToken);
        updatedTokens.put("refreshTokenValidUntil", ctx.tokens.refreshTokenValidUntil);
        
        result.put("tokens", updatedTokens);
        
        return result;
    }
    
    // ==================== METODY HTTP ====================
    
    private static byte[] getInvoiceByKsefNumber(
            String baseUrl, 
            String accessToken, 
            String ksefNumber) throws Exception {
        
        String url = normalizeUrl(baseUrl) + "/invoices/ksef/" + ksefNumber;
        
        System.err.println("[HTTP GET] " + url);
        
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Accept", "application/xml")
                .header("Authorization", "Bearer " + accessToken)
                .GET()
                .build();
        
        HttpResponse<byte[]> resp = HTTP_CLIENT.send(req, HttpResponse.BodyHandlers.ofByteArray());
        
        System.err.println("[HTTP Response] Status: " + resp.statusCode());
        
        if (resp.statusCode() == 404) {
            throw new IllegalArgumentException("Document not found with KSeF number: " + ksefNumber);
        }
        
        if (resp.statusCode() != 200) {
            String errorBody = new String(resp.body(), StandardCharsets.UTF_8);
            throw new IllegalStateException("Download failed: HTTP " + resp.statusCode() + 
                "\nResponse: " + errorBody);
        }
        
        byte[] invoiceXml = resp.body();
        System.err.println("✅ Document downloaded, size: " + invoiceXml.length + " bytes");
        
        return invoiceXml;
    }
    
    private static List<Map<String, Object>> downloadAllInvoices(
            SessionRuntimeContext ctx,
            List<Map<String, Object>> invoices,
            String downloadDir) throws Exception {
        
        Path dir = Path.of(downloadDir);
        Files.createDirectories(dir);
        
        List<Map<String, Object>> results = new ArrayList<>();
        int successCount = 0;
        int failCount = 0;
        
        System.err.println("Starting download of " + invoices.size() + " documents...");
        
        for (int i = 0; i < invoices.size(); i++) {
            Map<String, Object> invoice = invoices.get(i);
            String ksefNum = (String) invoice.get("ksefNumber");
            String invoiceNum = (String) invoice.get("invoiceNumber");
            
            System.err.print("[" + (i+1) + "/" + invoices.size() + "] " + 
                (invoiceNum != null ? invoiceNum + " " : "") + 
                "(" + ksefNum + ")... ");
            
            Map<String, Object> downloadResult = new LinkedHashMap<>();
            downloadResult.put("ksefNumber", ksefNum);
            downloadResult.put("invoiceNumber", invoiceNum);
            downloadResult.put("index", i);
            
            try {
                byte[] invoiceXml = getInvoiceByKsefNumber(
                    ctx.runtime.baseUrl, 
                    ctx.tokens.accessToken, 
                    ksefNum
                );
                
                // Generate safe filename
                String fileName = String.format("%03d_%s_%s.xml",
                    i + 1,
                    sanitizeFileName(invoiceNum != null ? invoiceNum : "no_number"),
                    sanitizeFileName(ksefNum)
                );
                
                Path filePath = dir.resolve(fileName);
                Files.write(filePath, invoiceXml);
                
                downloadResult.put("status", "SUCCESS");
                downloadResult.put("file", filePath.toString());
                downloadResult.put("size", invoiceXml.length);
                successCount++;
                
                System.err.println("✅");
                
            } catch (Exception e) {
                downloadResult.put("status", "ERROR");
                downloadResult.put("error", e.getMessage());
                failCount++;
                
                System.err.println("❌ " + e.getMessage());
            }
            
            results.add(downloadResult);
            
            // Small delay to avoid rate limiting (100ms between requests)
            if (i < invoices.size() - 1) {
                Thread.sleep(100);
            }
        }
        
        System.err.println("=== DOWNLOAD SUMMARY ===");
        System.err.println("Successfully downloaded: " + successCount);
        System.err.println("Failed: " + failCount);
        System.err.println("Total documents: " + invoices.size());
        
        return results;
    }
    
    private static List<Map<String, Object>> queryReceivedInvoices(
            String baseUrl, 
            String accessToken, 
            int daysBack,
            int pageSize) throws Exception {
        
        String url = normalizeUrl(baseUrl) + "/invoices/query/metadata";
        
        System.err.println("[HTTP POST] " + url);
        System.err.println("Querying documents from last " + daysBack + " days");
        
        // Prepare request body for RECEIVED invoices (SubjectType = SUBJECT2)
        Map<String, Object> requestBody = new LinkedHashMap<>();
        
        // Date range filter
        Map<String, Object> dateRange = new LinkedHashMap<>();
        dateRange.put("dateType", "INVOICING"); // INVOICING, ISSUE, DUE
        dateRange.put("from", OffsetDateTime.now().minusDays(daysBack).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        dateRange.put("to", OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        
        // Subject type = SUBJECT2 for received invoices
        requestBody.put("subjectType", "SUBJECT2");
        requestBody.put("dateRange", dateRange);
        
        String requestJson = OM.writeValueAsString(requestBody);
        
        List<Map<String, Object>> allInvoices = new ArrayList<>();
        int pageOffset = 0;
        String continuationToken = null;
        boolean hasMore = true;
        int pageNumber = 1;
        
        while (hasMore) {
            // Build URL with pagination
            String requestUrl = url;
            if (continuationToken != null) {
                requestUrl += "?continuationToken=" + continuationToken + "&pageSize=" + pageSize;
            } else {
                requestUrl += "?pageOffset=" + pageOffset + "&pageSize=" + pageSize;
            }
            
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(requestUrl))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer " + accessToken)
                    .POST(HttpRequest.BodyPublishers.ofString(requestJson))
                    .build();
            
            HttpResponse<String> resp = HTTP_CLIENT.send(req, HttpResponse.BodyHandlers.ofString());
            
            System.err.println("Page " + pageNumber + " - HTTP Status: " + resp.statusCode());
            
            if (resp.statusCode() != 200) {
                throw new IllegalStateException("Query failed: HTTP " + resp.statusCode() + "\nResponse: " + resp.body());
            }
            
            // Parse response
            Map<String, Object> response = OM.readValue(resp.body(), Map.class);
            
            // Get invoices from this page
            List<Map<String, Object>> pageInvoices = (List<Map<String, Object>>) response.get("invoices");
            if (pageInvoices != null) {
                allInvoices.addAll(pageInvoices);
                System.err.println("  Found " + pageInvoices.size() + " documents on this page");
            }
            
            // Check for continuation token
            continuationToken = (String) response.get("continuationToken");
            if (continuationToken == null || continuationToken.isEmpty()) {
                hasMore = false;
            } else {
                pageOffset += pageSize;
                pageNumber++;
                System.err.println("  Continuation token present, fetching next page...");
            }
            
            // Safety limit
            if (pageOffset > 1000) {
                System.err.println("⚠️  Safety limit reached (1000+ documents)");
                break;
            }
        }
        
        System.err.println("✅ Total documents found: " + allInvoices.size());
        return allInvoices;
    }
    
    // ==================== METODY POMOCNICZE ====================
    
    private static SessionRuntimeContext loadSessionContext(Path file) throws Exception {
        return OM.readValue(Files.newInputStream(file), SessionRuntimeContext.class);
    }
    
    private static boolean isTokenValid(String validUntil) {
        if (validUntil == null || validUntil.trim().isEmpty()) {
            return false;
        }
        
        try {
            OffsetDateTime expiry = OffsetDateTime.parse(validUntil);
            return OffsetDateTime.now().plusSeconds(30).isBefore(expiry);
        } catch (Exception e) {
            return false;
        }
    }
    
    private static SessionRuntimeContext refreshTokens(SessionRuntimeContext ctx) throws Exception {
        String refreshUrl = normalizeUrl(ctx.runtime.baseUrl) + "/auth/token/refresh";
        
        Map<String, String> requestBody = new LinkedHashMap<>();
        requestBody.put("refreshToken", ctx.tokens.refreshToken);
        
        String requestJson = OM.writeValueAsString(requestBody);
        
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(refreshUrl))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestJson))
                .build();
        
        HttpResponse<String> resp = HTTP_CLIENT.send(req, HttpResponse.BodyHandlers.ofString());
        
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("Token refresh failed: HTTP " + resp.statusCode());
        }
        
        TokenRefreshResponse refreshResponse = OM.readValue(resp.body(), TokenRefreshResponse.class);
        
        // Update context
        ctx.tokens.accessToken = refreshResponse.accessToken.token;
        ctx.tokens.accessTokenValidUntil = refreshResponse.accessToken.validUntil;
        ctx.tokens.refreshToken = refreshResponse.refreshToken.token;
        ctx.tokens.refreshTokenValidUntil = refreshResponse.refreshToken.validUntil;
        
        return ctx;
    }
    
    private static String normalizeUrl(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
    
    private static String sanitizeFileName(String name) {
        if (name == null) return "unknown";
        return name.replaceAll("[^a-zA-Z0-9._-]", "_").replaceAll("_+", "_");
    }
    
    private static String getBaseUrl(String environment) {
        return "test".equals(environment) 
            ? "https://api-test.ksef.mf.gov.pl/api/v2"
            : "https://api.ksef.mf.gov.pl/api/v2";
    }

	private static String resolveBaseUrl(OdooInput odooInput, Map<String, Object> context) {
		String baseUrl = null;
		
		// Priority 1: Z config.base_url (bezpośrednio z Python)
		if (odooInput.config != null && odooInput.config.base_url != null && 
			!odooInput.config.base_url.trim().isEmpty()) {
			baseUrl = odooInput.config.base_url.trim();
			System.err.println("GetReceivedInvoices: Using base_url from Python config: " + baseUrl);
		}
		
		// Priority 2: Z context.runtime.baseUrl (z poprzedniej operacji)
		if ((baseUrl == null || baseUrl.isEmpty()) && context != null) {
			Map<String, Object> runtimeMap = (Map<String, Object>) context.get("runtime");
			if (runtimeMap != null && runtimeMap.containsKey("baseUrl")) {
				baseUrl = (String) runtimeMap.get("baseUrl");
				System.err.println("GetReceivedInvoices: Using baseUrl from context.runtime: " + baseUrl);
			}
		}
		
		// Priority 3: Oblicz z environment (fallback)
		if ((baseUrl == null || baseUrl.isEmpty()) && odooInput.config != null && 
			odooInput.config.environment != null) {
			baseUrl = odooInput.config.environment.equals("production") 
				? "https://api.ksef.mf.gov.pl/api/v2" 
				: "https://api-test.ksef.mf.gov.pl/api/v2";
			System.err.println("GetReceivedInvoices: Calculated baseUrl from environment: " + baseUrl);
		}
		
		// Priority 4: Domyślny (testowy)
		if (baseUrl == null || baseUrl.isEmpty()) {
			baseUrl = "https://api-test.ksef.mf.gov.pl/api/v2";
			System.err.println("GetReceivedInvoices WARN: Using default test baseUrl: " + baseUrl);
		}
		
		// Normalizuj URL
		return normalizeBaseUrl(baseUrl);
	}

	private static String normalizeBaseUrl(String url) {
		if (url == null || url.isEmpty()) return url;
		return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
	}
    
    // ==================== DTO CLASSES ====================
    
    // DTO dla Odoo input/output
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
    
    // DTO dla SessionRuntimeContext (używany w legacy mode)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SessionRuntimeContext {
        public Runtime runtime;
        public Context context;
        public Session session;
        public Tokens tokens;
        
        @JsonIgnoreProperties(ignoreUnknown = true)
        public static class Runtime {
            public String baseUrl;
            public String integrationMode;
        }
        
        @JsonIgnoreProperties(ignoreUnknown = true)
        public static class Context {
            public String nip;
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
    
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class TokenRefreshResponse {
        public TokenInfo accessToken;
        public TokenInfo refreshToken;
    }
    
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class TokenInfo {
        public String token;
        public String validUntil;
    }
}
