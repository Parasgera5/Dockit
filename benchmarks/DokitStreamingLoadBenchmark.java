import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

public class DokitStreamingLoadBenchmark {

    private static final String BASE_URL = "http://localhost:8080/api";
    private static final String EMAIL = "bench@dokit.dev";
    private static final String PASSWORD = "benchpassword123";

    public static void main(String[] args) throws Exception {
        String sampleFilePath = args.length > 0 ? args[0] : "test-samples/huge_1gb.txt";
        int concurrentUploads = args.length > 1 ? Integer.parseInt(args[1]) : 5;

        Path filePath = Path.of(sampleFilePath);
        if (!Files.exists(filePath)) {
            System.err.println("Sample file not found: " + filePath.toAbsolutePath());
            return;
        }

        long fileSizeBytes = Files.size(filePath);
        double fileSizeMb = fileSizeBytes / (1024.0 * 1024.0);
        String filename = filePath.getFileName().toString();

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .build();

        // Register benchmark user if needed
        String regJson = String.format("{\"email\":\"%s\",\"password\":\"%s\"}", EMAIL, PASSWORD);
        client.send(HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/auth/register"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(regJson))
                .build(), HttpResponse.BodyHandlers.ofString());

        String authHeader = "Basic " + Base64.getEncoder()
                .encodeToString((EMAIL + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));

        ExecutorService pool = Executors.newFixedThreadPool(concurrentUploads);
        CountDownLatch latch = new CountDownLatch(concurrentUploads);
        List<Long> latenciesMs = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger failCount = new AtomicInteger(0);

        System.out.printf("Starting STREAMING load test: %d simultaneous uploads of %s (%.1f MB each = %.2f GB total)%n",
                concurrentUploads, filename, fileSizeMb, (fileSizeMb * concurrentUploads) / 1024.0);

        long benchmarkStart = System.nanoTime();

        for (int i = 0; i < concurrentUploads; i++) {
            final int workerNum = i + 1;
            pool.submit(() -> {
                long reqStart = System.nanoTime();
                String boundary = "----DokitStreamBoundary" + workerNum + "_" + System.nanoTime();
                byte[] headerBytes = ("--" + boundary + "\r\n"
                        + "Content-Disposition: form-data; name=\"file\"; filename=\"" + filename + "\"\r\n"
                        + "Content-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8);
                byte[] footerBytes = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);

                try {
                    HttpRequest uploadReq = HttpRequest.newBuilder()
                            .uri(URI.create(BASE_URL + "/documents/upload"))
                            .timeout(Duration.ofMinutes(5))
                            .header("Authorization", authHeader)
                            .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                            .POST(HttpRequest.BodyPublishers.ofInputStream(() -> {
                                try {
                                    List<InputStream> streams = List.of(
                                            new ByteArrayInputStream(headerBytes),
                                            Files.newInputStream(filePath),
                                            new ByteArrayInputStream(footerBytes)
                                    );
                                    return new SequenceInputStream(Collections.enumeration(streams));
                                } catch (IOException e) {
                                    throw new UncheckedIOException(e);
                                }
                            }))
                            .build();

                    HttpResponse<String> res = client.send(uploadReq, HttpResponse.BodyHandlers.ofString());
                    long elapsedMs = (System.nanoTime() - reqStart) / 1_000_000;

                    if (res.statusCode() == 200) {
                        successCount.incrementAndGet();
                        latenciesMs.add(elapsedMs);
                        System.out.printf("  [Thread %d] 200 OK in %d ms%n", workerNum, elapsedMs);
                    } else {
                        failCount.incrementAndGet();
                        System.out.printf("  [Thread %d] FAILED (HTTP %d): %s%n", workerNum, res.statusCode(), res.body());
                    }
                } catch (Exception e) {
                    failCount.incrementAndGet();
                    System.out.printf("  [Thread %d] ERROR: %s%n", workerNum, e.getMessage());
                } finally {
                    latch.countDown();
                }
            });
        }

        latch.await();
        long totalElapsedMs = (System.nanoTime() - benchmarkStart) / 1_000_000;
        pool.shutdown();

        Collections.sort(latenciesMs);
        double totalMbTransferred = successCount.get() * fileSizeMb;
        double mbPerSec = totalMbTransferred / Math.max(totalElapsedMs / 1000.0, 0.001);

        System.out.println("\n============= DOKIT 1GB STREAMING RESULTS =============");
        System.out.printf("Simultaneous Uploads : %d (Success: %d | Failed: %d)%n",
                concurrentUploads, successCount.get(), failCount.get());
        System.out.printf("Total Data Ingested  : %.2f MB (%.2f GB)%n", totalMbTransferred, totalMbTransferred / 1024.0);
        System.out.printf("Total Wall Time      : %d ms (%.2f sec)%n", totalElapsedMs, totalElapsedMs / 1000.0);
        System.out.printf("Aggregate Bandwidth  : %.2f MB/sec%n", mbPerSec);
        if (!latenciesMs.isEmpty()) {
            System.out.printf("Latency P50          : %d ms%n", percentile(latenciesMs, 50));
            System.out.printf("Latency Max          : %d ms%n", latenciesMs.get(latenciesMs.size() - 1));
        }
        System.out.println("=======================================================");
    }

    private static long percentile(List<Long> sorted, double pct) {
        int idx = (int) Math.ceil((pct / 100.0) * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(idx, sorted.size() - 1)));
    }
}