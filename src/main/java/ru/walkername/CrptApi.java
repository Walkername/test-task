package ru.walkername;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * <h5>Requests</h5> In order to send request you need to get authentication token
 * <br></br>
 * <h5>Auth. Tokens</h5> In order to get authentication token, you need to get random data,
 * and they need to be signed
 */
public class CrptApi {

    private static final String BASE_URL = "https://ismp.crpt.ru";
    private static final String CREATE_DOCUMENT_URN = "/api/v3/lk/documents/create";

    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final RateLimiter rateLimiter;

    /**
     * Constructor: window = timeUnit (1 unit), requestLimit = number of requests per window..
     *
     * @param timeUnit     TimeUnit specifies the window (second/minute, etc.)
     * @param requestLimit request limit in the window
     */
    public CrptApi(TimeUnit timeUnit, int requestLimit) {
        Objects.requireNonNull(timeUnit, "timeUnit is required");
        if (requestLimit <= 0) {
            throw new IllegalArgumentException("requestLimit must be greater than 0");
        }
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
        this.objectMapper = new ObjectMapper();
        this.rateLimiter = new RateLimiter(timeUnit.toMillis(1), requestLimit);
    }

    /**
     * Main method: creating document "INTRODUCE_GOODS" .
     *
     * @param document     Java-object (will be serialized to JSON); example structure -
     *                     like in the documentation "Opisanie-API-GIS-MP.pdf".
     * @param signature    detached signature (in base64) — string
     * @param productGroup optional product group code (pg parameter in query)
     * @return {@code DocumentCreatedResponse} with code and body
     * @throws IOException          on serialization/query error
     * @throws InterruptedException on interruption
     */
    public DocumentCreatedResponse createGoodsIntroduction(
            IntroduceGoodDocument document,
            String productGroup,
            String signature
    ) throws InterruptedException, IOException {
        Objects.requireNonNull(document, "document is required");
        Objects.requireNonNull(productGroup, "productGroup is required for query pg");
        Objects.requireNonNull(signature, "signature is required");

        rateLimiter.acquire();

        byte[] docJsonBytes;
        try {
            String docJson = objectMapper.writeValueAsString(document);
            docJsonBytes = docJson.getBytes(StandardCharsets.UTF_8);
        } catch (JsonProcessingException e) {
            throw new IOException("Error: document serialization to JSON", e);
        }

        String productDocument = Base64.getEncoder().encodeToString(docJsonBytes);

        Map<String, Object> bodyNode = new HashMap<>();
        bodyNode.put("document_format", "MANUAL"); // JSON format
        bodyNode.put("product_document", productDocument); // Document content in Base64
        bodyNode.put("sign", signature);
        bodyNode.put("type", "LP_INTRODUCE_GOODS"); // type for JSON

        String requestBody = objectMapper.writeValueAsString(bodyNode);
        String requestURI = BASE_URL + CREATE_DOCUMENT_URN;
        if (!productGroup.isBlank()) {
            // if someone wants to put pg with spaces or some special symbols
            String pg = URLEncoder.encode(productGroup, StandardCharsets.UTF_8);
            requestURI = requestURI + "?pg=" + pg;
            bodyNode.put("product_group", pg);
        }

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(requestURI))
                .timeout(Duration.ofSeconds(60))
                .header("Content-type", "application/json")
                .header("Accept", "*/*")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        return DocumentCreatedResponse.fromHttpResponse(response, objectMapper);
    }

    private static class RateLimiter {

        private final long timeWindow;
        private final int requestLimit;
        private final Deque<Long> requests = new ArrayDeque<>();

        public RateLimiter(long timeWindow, int requestLimit) {
            this.timeWindow = timeWindow;
            this.requestLimit = requestLimit;
        }

        public void acquire() throws InterruptedException {
            synchronized (this) {
                while (true) {
                    long current = System.currentTimeMillis();
                    clearOld(current);

                    // new request if limit is not exceeded
                    if (requests.size() < requestLimit) {
                        requests.add(current);
                        return;
                    } else { // limit is exceeded
                        if (!requests.isEmpty()) {
                            // compute time to wait until the oldest doesn't fall
                            // into the current time window
                            // and clearOld() after that
                            long oldest = requests.peekFirst();
                            long waitTime = (oldest + timeWindow) - current;
                            if (waitTime <= 0) {
                                continue;
                            }
                            this.wait(waitTime);
                        }
                    }
                }
            }
        }

        private void clearOld(long current) {
            boolean removed = false;
            while (!requests.isEmpty()) {
                // if time was passed since oldest request
                // then remove it and free space for new request
                long oldest = requests.peekFirst();
                if (oldest + timeWindow <= current) {
                    requests.removeFirst();
                    removed = true;
                } else {
                    break;
                }
            }
            if (removed) {
                this.notifyAll();
            }
        }

    }

    public static class DocumentCreatedResponse {

        // Common fields
        private final int statusCode;
        private final String body;

        // Fields for special response
        private final String value;
        private final String code;
        private final String errorMessage;
        private final String description;

        private DocumentCreatedResponse(int statusCode, String body, String value, String code, String errorMessage, String description) {
            this.statusCode = statusCode;
            this.body = body;
            this.value = value;
            this.code = code;
            this.errorMessage = errorMessage;
            this.description = description;
        }

        public static DocumentCreatedResponse fromHttpResponse(HttpResponse<String> response, ObjectMapper objectMapper) {
            String body = response.body();
            String value = null;
            String code = null;
            String errorMessage = null;
            String description = null;
            try {
                JsonNode tree = objectMapper.readTree(body);
                if (tree.has("value")) {
                    value = tree.get("value").asText();
                }
                if (tree.has("code")) {
                    code = tree.get("code").asText();
                }
                if (tree.has("error_message")) {
                    errorMessage = tree.get("error_message").asText();
                }
                if (tree.has("description")) {
                    description = tree.get("description").asText();
                }
            } catch (JsonProcessingException e) {
                throw new RuntimeException("Error: failed to parse from HttpResponse", e);
            }
            return new DocumentCreatedResponse(response.statusCode(), body, value, code, errorMessage, description);
        }

        public String getValue() {
            return value;
        }

        public String getCode() {
            return code;
        }

        public String getErrorMessage() {
            return errorMessage;
        }

        public String getDescription() {
            return description;
        }

        public int getStatusCode() {
            return statusCode;
        }

        public String getBody() {
            return body;
        }

        @Override
        public String toString() {
            return "DocumentCreatedResponse{" +
                    "statusCode=" + statusCode +
                    ", body='" + body + '\'' +
                    ", value='" + value + '\'' +
                    ", code='" + code + '\'' +
                    ", errorMessage='" + errorMessage + '\'' +
                    ", description='" + description + '\'' +
                    '}';
        }
    }

    public static class IntroduceGoodDocument {

        private Description description;

        @JsonProperty("doc_id")
        private String docId;

        @JsonProperty("doc_status")
        private String docStatus;

        @JsonProperty("doc_type")
        private String docType;

        @JsonProperty("importRequest")
        private Boolean importRequest;

        @JsonProperty("owner_inn")
        private String ownerInn;

        @JsonProperty("participant_inn")
        private String participantInn;

        @JsonProperty("producer_inn")
        private String producerInn;

        @JsonProperty("production_date")
        private String productionDate;

        @JsonProperty("production_type")
        private String productionType;

        private List<Product> products;

        @JsonProperty("reg_date")
        private String regDate;

        @JsonProperty("reg_number")
        private String regNumber;

        public Description getDescription() {
            return description;
        }

        public void setDescription(Description description) {
            this.description = description;
        }

        public String getDocId() {
            return docId;
        }

        public void setDocId(String docId) {
            this.docId = docId;
        }

        public String getDocStatus() {
            return docStatus;
        }

        public void setDocStatus(String docStatus) {
            this.docStatus = docStatus;
        }

        public String getDocType() {
            return docType;
        }

        public void setDocType(String docType) {
            this.docType = docType;
        }

        public Boolean getImportRequest() {
            return importRequest;
        }

        public void setImportRequest(Boolean importRequest) {
            this.importRequest = importRequest;
        }

        public String getOwnerInn() {
            return ownerInn;
        }

        public void setOwnerInn(String ownerInn) {
            this.ownerInn = ownerInn;
        }

        public String getParticipantInn() {
            return participantInn;
        }

        public void setParticipantInn(String participantInn) {
            this.participantInn = participantInn;
        }

        public String getProducerInn() {
            return producerInn;
        }

        public void setProducerInn(String producerInn) {
            this.producerInn = producerInn;
        }

        public String getProductionDate() {
            return productionDate;
        }

        public void setProductionDate(String productionDate) {
            this.productionDate = productionDate;
        }

        public String getProductionType() {
            return productionType;
        }

        public void setProductionType(String productionType) {
            this.productionType = productionType;
        }

        public List<Product> getProducts() {
            return products;
        }

        public void setProducts(List<Product> products) {
            this.products = products;
        }

        public String getRegDate() {
            return regDate;
        }

        public void setRegDate(String regDate) {
            this.regDate = regDate;
        }

        public String getRegNumber() {
            return regNumber;
        }

        public void setRegNumber(String regNumber) {
            this.regNumber = regNumber;
        }

        public static class Description {
            @JsonProperty("participantInn")
            private String participantInn;

            public String getParticipantInn() {
                return participantInn;
            }

            public void setParticipantInn(String participantInn) {
                this.participantInn = participantInn;
            }
        }

        public static class Product {
            @JsonProperty("certificate_document")
            private String certificateDocument;

            @JsonProperty("certificate_document_date")
            private String certificateDocumentDate;

            @JsonProperty("certificate_document_number")
            private String certificateDocumentNumber;

            @JsonProperty("owner_inn")
            private String ownerInn;

            @JsonProperty("producer_inn")
            private String producerInn;

            @JsonProperty("production_date")
            private String productionDate;

            @JsonProperty("tnved_code")
            private String tnvedCode;

            @JsonProperty("uit_code")
            private String uitCode;

            @JsonProperty("uitu_code")
            private String uituCode;

            public String getCertificateDocument() {
                return certificateDocument;
            }

            public void setCertificateDocument(String certificateDocument) {
                this.certificateDocument = certificateDocument;
            }

            public String getCertificateDocumentDate() {
                return certificateDocumentDate;
            }

            public void setCertificateDocumentDate(String certificateDocumentDate) {
                this.certificateDocumentDate = certificateDocumentDate;
            }

            public String getCertificateDocumentNumber() {
                return certificateDocumentNumber;
            }

            public void setCertificateDocumentNumber(String certificateDocumentNumber) {
                this.certificateDocumentNumber = certificateDocumentNumber;
            }

            public String getOwnerInn() {
                return ownerInn;
            }

            public void setOwnerInn(String ownerInn) {
                this.ownerInn = ownerInn;
            }

            public String getProducerInn() {
                return producerInn;
            }

            public void setProducerInn(String producerInn) {
                this.producerInn = producerInn;
            }

            public String getProductionDate() {
                return productionDate;
            }

            public void setProductionDate(String productionDate) {
                this.productionDate = productionDate;
            }

            public String getTnvedCode() {
                return tnvedCode;
            }

            public void setTnvedCode(String tnvedCode) {
                this.tnvedCode = tnvedCode;
            }

            public String getUitCode() {
                return uitCode;
            }

            public void setUitCode(String uitCode) {
                this.uitCode = uitCode;
            }

            public String getUituCode() {
                return uituCode;
            }

            public void setUituCode(String uituCode) {
                this.uituCode = uituCode;
            }
        }
    }

}