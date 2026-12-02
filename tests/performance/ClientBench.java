package ai.kent.code;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.json.JSONObject;

/** Host-JVM measurements, run in a fresh temporary directory. Argument: empty benchmark directory. */
public class ClientBench {
    private static double ms(long start) { return (System.nanoTime() - start) / 1e6; }
    private static long used() { Runtime r = Runtime.getRuntime(); return r.totalMemory() - r.freeMemory(); }

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        Files.createDirectory(root);
        ChatJournal chat = new ChatJournal(root.toFile());
        String body = "проверка ".repeat(128);
        for (int i = 0; i < 2500; i++) chat.append("fixture", "Ответ", body);
        long start = System.nanoTime();
        if (chat.recent(120).size() != 120) throw new AssertionError();
        System.out.printf("chat_recent_120_of_2500_ms=%.2f%n", ms(start));
        String old = "line of source\n".repeat(12_000);
        String now = old.substring(0, 90_000) + "new line\n" + old.substring(90_000);
        start = System.nanoTime();
        if (!WorkDiff.between("source.txt", old, now).contains("+new line")) throw new AssertionError();
        System.out.printf("diff_12000_lines_ms=%.2f%n",ms(start));

        File cache = Files.createDirectory(root.resolve("cache")).toFile();
        ProjectService projects = new ProjectService(new SafeWorkspace(root.resolve("workspace").toFile()), cache);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (int i = 0; i < 256; i++) {
                zip.putNextEntry(new ZipEntry("src/file" + i + ".txt"));
                zip.write("abcdefg\n".repeat(1024).getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        start = System.nanoTime();
        try (ProjectService.PreparedImport prepared = projects.prepareZip(new ByteArrayInputStream(bytes.toByteArray()), "")) {
            if (prepared.fileCount != 256) throw new AssertionError();
            projects.publish(prepared, projects.prepareTarget("benchmark"), false);
        }
        System.out.printf("import_256_files_2097152_bytes_ms=%.2f%n",ms(start));
        String chunk = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"строка\"}}]}\n\n";
        String end = "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";
        byte[] stream = (chunk.repeat(6000) + end).getBytes(StandardCharsets.UTF_8);
        System.gc();
        long baseline = used();
        AtomicLong peak = new AtomicLong(baseline);
        start = System.nanoTime();
        JSONObject response = new ProviderStream("chat", part -> peak.accumulateAndGet(used(), Math::max))
                .read(new ByteArrayInputStream(stream), false, () -> false);
        if (response.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content").length() != 36000)
            throw new AssertionError();
        System.out.printf("sse_6000_events_ms=%.2f sampled_heap_growth_bytes=%d%n",ms(start),peak.get()-baseline);
    }
}
