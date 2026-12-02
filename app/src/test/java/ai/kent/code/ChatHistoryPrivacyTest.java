package ai.kent.code;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

public class ChatHistoryPrivacyTest {
    @Rule public TemporaryFolder root = new TemporaryFolder();

    @Test public void pagesAreScopedAndCursorIsExclusiveAcrossOldSegment() throws Exception {
        ChatJournal journal = new ChatJournal(root.getRoot());
        journal.append("История", "Старая запись без задачи");
        ChatJournal.Record first = journal.append("one", "КЕНТ", "Первое");
        journal.append("two", "КЕНТ", "Из другой задачи");
        Files.move(root.getRoot().toPath().resolve("kent_chat.jsonl"),
                root.getRoot().toPath().resolve("kent_chat_previous.jsonl"));
        ChatJournal.Record last = journal.append("one", "КЕНТ", "Последнее");
        List<ChatJournal.Record> page = journal.page("one", last.id, 2);
        assertEquals(1, page.size());
        assertEquals(first.id, page.get(0).id);
        assertEquals(4, journal.page(null, "", 10).size());
        assertEquals(0, journal.page("one", "expired-cursor", 10).size());
    }

    @Test public void exportsOnlyPublicRecordFieldsAndRedactsAllSavedAccounts() throws Exception {
        String key = "arbitrary opaque credential";
        org.json.JSONObject row = new org.json.JSONObject().put("missionId", "one").put("time", 1)
                .put("text", "payload " + key + "-longer").put("title", key)
                .put("signature", "provider-private-field").put("native_state", new org.json.JSONObject().put("secret", "unknown"));
        Files.write(root.getRoot().toPath().resolve("kent_chat.jsonl"), (row + "\n").getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        new ChatJournal(root.getRoot()).export(output, key, key + "-longer");
        org.json.JSONObject safe = new org.json.JSONObject(output.toString("UTF-8"));
        assertEquals(4, safe.length());
        assertEquals("payload [секрет скрыт]", safe.getString("text"));
        assertFalse(safe.has("native_state"));
        assertFalse(safe.has("signature"));
    }

    @Test public void secretFieldsAreRemovedBeforeAppendAndFromLegacyExports() throws Exception {
        Files.write(root.getRoot().toPath().resolve("kent_chat.jsonl"),
                "{\"title\":\"HTTP\",\"text\":\"?key=private-value&model=x\"}\n".getBytes(StandardCharsets.UTF_8));
        ChatJournal journal = new ChatJournal(root.getRoot());
        journal.append("net", "Ошибка", "{\"x-goog-api-key\":\"private-value\"}");
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        journal.export(output);
        assertFalse(output.toString("UTF-8").contains("private-value"));
        assertTrue(output.toString("UTF-8").contains("model=x"));
        String active = "opaque-fixture-key";
        for (int n = 1; n <= active.length(); n++) {
            assertEquals("fragment [секрет скрыт]", SensitiveData.partial("fragment " + active.substring(0, n), active));
        }
    }
}
