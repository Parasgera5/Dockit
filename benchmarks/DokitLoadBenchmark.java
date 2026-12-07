import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public class DokitLoadBenchmark {

    private static final String BASE_URL = "http://localhost:8080/api";
    private static final String EMAIL = "bench@dokit.dev";
    private static final String PASSWORD = "benchpassword123";
    private static final int TOTAL_REQUESTS = 50;
    private static final int CONCURRENCY = 20;

    public static void main(String[] args) throws Exception {
        String sampleFilePath = args.length > 0 ? args[0] : "test-samples/small_sample.txt";
        Path filePath = Path.of(sampleFilePath);
        if (!Files.exists(filePath)) {
            System.err.println("Sample file not found: " + filePath.toAbsolutePath());
            return;
        }

        byte[] fileBytes = Files.readAllBytes(filePath);
        String filename = filePath.getFileName().toString();

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();

        // 1. Register benchmark user (ignore if already registered)
        String regJson = String.format("{\"email\":\"%s\",\"password\":\"%s\"}", EMAIL, PASSWORD);
        HttpRequest regReq = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/auth/register"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(regJson))
                .build();
        client.send(regReq, HttpResponse.BodyHandlers.ofString());

        String authHeader = "Basic " + Base64.getEncoder()
                .encodeToString((EMAIL + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));

        // 2. Build multipart payload once
        String boundary = "----DokitBenchBoundary" + System.currentTimeMillis();
        byte[] multipartBody = buildMultipart(boundary, filename, fileBytes);

        ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY);
        CountDownLatch latch = new CountDownLatch(TOTAL_REQUESTS);
        List<Long> latenciesMs = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger failCount = new AtomicInteger(0);

        System.out.printf("Starting load test: %d uploads (%d concurrent threads) using %s (%.1f KB)%n",
                TOTAL_REQUESTS, CONCURRENCY, filename, fileBytes.length / 1024.0);

        long benchmarkStart = System.nanoTime();

        for (int i = 0; i < TOTAL_REQUESTS; i++) {
            pool.submit(() -> {
                long reqStart = System.nanoTime();
                try {
                    HttpRequest uploadReq = HttpRequest.newBuilder()
                            .uri(URI.create(BASE_URL + "/documents/upload"))
                            .header("Authorization", authHeader)
                            .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                            .POST(HttpRequest.BodyPublishers.ofByteArray(multipartBody))
                            .build();

                    HttpResponse<String> res = client.send(uploadReq, HttpResponse.BodyHandlers.ofString());
                    long elapsedMs = (System.nanoTime() - reqStart) / 1_000_000;

                    if (res.statusCode() == 200) {
                        successCount.incrementAndGet();
                        latenciesMs.add(elapsedMs);
                    } else {
                        failCount.incrementAndGet();
                    }
                } catch (Exception e) {
                    failCount.incrementAndGet();
                } finally {
                    latch.countDown();
                }
            });
        }

        latch.await();
        long totalElapsedMs = (System.nanoTime() - benchmarkStart) / 1_000_000;
        pool.shutdown();

        Collections.sort(latenciesMs);
        double throughput = (successCount.get() * 1000.0) / Math.max(totalElapsedMs, 1);

        System.out.println("\n================ DOKIT LOAD TEST RESULTS ================");
        System.out.printf("Total Requests : %d (Success: %d | Failed: %d)%n",
                TOTAL_REQUESTS, successCount.get(), failCount.get());
        System.out.printf("Total Wall Time: %d ms%n", totalElapsedMs);
        System.out.printf("Throughput     : %.2f req/sec%n", throughput);
        if (!latenciesMs.isEmpty()) {
            double avg = latenciesMs.stream().mapToLong(Long::longValue).average().orElse(0);
            System.out.printf("Latency Avg    : %.1f ms%n", avg);
            System.out.printf("Latency P50    : %d ms%n", percentile(latenciesMs, 50));
            System.out.printf("Latency P95    : %d ms%n", percentile(latenciesMs, 95));
            System.out.printf("Latency P99    : %d ms%n", percentile(latenciesMs, 99));
            System.out.printf("Latency Max    : %d ms%n", latenciesMs.get(latenciesMs.size() - 1));
        }
        System.out.println("=========================================================");
    }

    private static long percentile(List<Long> sorted, double pct) {
        int idx = (int) Math.ceil((pct / 100.0) * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(idx, sorted.size() - 1)));
    }

    private static byte[] buildMultipart(String boundary, String filename, byte[] fileBytes) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Disposition: form-data; name=\"file\"; filename=\"" + filename + "\"\r\n")
                .getBytes(StandardCharsets.UTF_8));
        out.write("Content-Type: application/octet-stream\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        out.write(fileBytes);
        out.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }
}