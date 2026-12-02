package ai.kent.code;

import org.json.JSONObject;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public final class MissionStoreTest {
    private static final class MemoryFile implements MissionStore.Persistence {
        private byte[] bytes;
        private boolean failWrites;

        @Override public byte[] read() { return bytes; }

        @Override public void write(byte[] data) throws IOException {
            if (failWrites) throw new IOException("Testing failed write");
            bytes = data;
        }
    }

    @Test public void selectionDoesNotChangeRunningTaskAndQueuedTaskCanBeCancelled() {
        MemoryFile file = new MemoryFile();
        MissionStore store = new MissionStore(file);
        MissionStore.Mission active = store.begin("Подготовить проект", "ai_flex", "model");
        MissionStore.Mission waiting = store.create("Задача в очереди", "openrouter", "model2", "lab-01");
        assertEquals(MissionStore.WAITING, waiting.status);
        assertEquals(waiting.id, store.selected().id);
        assertEquals(active.id, store.active().id);
        assertThrows(IllegalStateException.class, () -> store.resume(waiting.id, "openrouter", "model2"));
        assertThrows(IllegalStateException.class, store::clear);
        store.cancel(waiting.id);
        store.noteResult("Проект готов");
        store.finish(MissionStore.DONE);
        assertNull(store.active());

        MissionStore restored = new MissionStore(file);
        assertEquals(MissionStore.DONE, restored.find(active.id).status);
        assertEquals("Проект готов", restored.find(active.id).result);
        assertEquals(MissionStore.CANCELLED, restored.find(waiting.id).status);
        assertEquals("lab-01", restored.find(waiting.id).workspaceId);
        assertThrows(IllegalStateException.class, () -> restored.resume(active.id, "openrouter", "model2"));
    }

    @Test public void unknownSideEffectRequiresSeparateReviewAndSurvivesRestart() throws Exception {
        MemoryFile file = new MemoryFile();
        MissionStore store = new MissionStore(file);
        MissionStore.Mission mission = store.begin("Обновить README", "ai_flex", "model");
        store.checkpoint(new JSONObject().put("stage", "Подготовка").put("summary", "Тесты исходной версии пройдены")
                .put("next", "Обновить инструкцию").put("completed", 1).put("total", 2)
                .put("decisions", "Хранить документы в корне"));
        store.noteStructure("README.md\nsrc/\n");
        store.startAction("write_file", "README.md", true);
        MissionStore restored = new MissionStore(file);
        restored.recoverInterrupted();
        MissionStore.Mission recovered = restored.find(mission.id);
        assertEquals(MissionStore.REVIEW, recovered.status);
        assertTrue(recovered.needsReview());
        assertFalse(recovered.canMarkVerified());
        assertThrows(IllegalStateException.class, () -> restored.markVerified(mission.id));
        assertTrue(recovered.resumePrompt().contains("Действие с неопределённым результатом write_file README.md"));
        assertTrue(recovered.resumePrompt().contains("Хранить документы в корне"));
        assertTrue(recovered.resumePrompt().contains("src/"));
        assertThrows(IllegalStateException.class, () -> restored.resume(mission.id, "ai_flex", "model"));

        MissionStore.Mission restarted = restored.resume(mission.id, "ai_flex", "model", true);
        assertEquals(2, restarted.attempts);
        assertFalse(restarted.needsReview());
        String action = restored.startAction("read_file", "README.md", false);
        restored.finishAction(action, MissionStore.SUCCEEDED, "Прочитано", false);
        restored.noteResult("Инструкция обновлена");
        restored.finish(MissionStore.REVIEW);
        assertTrue(restored.find(mission.id).canMarkVerified());
        restored.markVerified(mission.id);
        assertEquals(MissionStore.DONE, new MissionStore(file).find(mission.id).status);
    }

    @Test public void interruptedReadCanBeRestartedAndFailedIntentRollsBack() {
        MemoryFile file = new MemoryFile();
        MissionStore store = new MissionStore(file);
        MissionStore.Mission mission = store.begin("Чтение", "ai_flex", "m");
        file.failWrites = true;
        assertThrows(IllegalStateException.class, () -> store.startAction("write_file", "src/a", true));
        assertEquals(0, store.active().tools);
        file.failWrites = false;
        String reading = store.startAction("read_file", "src/a", false);
        MissionStore restored = new MissionStore(file);
        restored.recoverInterrupted();
        assertEquals(MissionStore.PAUSED, restored.find(mission.id).status);
        assertTrue(restored.find(mission.id).events.stream().anyMatch(event -> reading.equals(event.id)
                && MissionStore.INTERRUPTED.equals(event.outcome)));
        assertNotNull(restored.resume(mission.id, "ai_flex", "m"));
        restored.finish(MissionStore.CANCELLED);
        assertEquals(MissionStore.CANCELLED, restored.find(mission.id).status);
    }

    @Test public void compactionRetainsLatestChangeAndAggregatesRepeatedErrors() throws Exception {
        MemoryFile file = new MemoryFile();
        MissionStore store = new MissionStore(file);
        MissionStore.Mission mission = store.begin("Исправить проект", "ai_flex", "m");
        String first = store.startAction("write_file", "src/a", true);
        store.finishAction(first, MissionStore.SUCCEEDED, "Файл записан", true, "-old\n+new\n");
        for (int i = 0; i < 80; i++) {
            String action = store.startAction("read_file", "src/a", false);
            store.finishAction(action, MissionStore.FAILED, "Недоступно", false);
        }
        store.finish(MissionStore.ERROR);
        MissionStore restored = new MissionStore(file);
        MissionStore.Mission archived = restored.find(mission.id);
        assertEquals(List.of("src/a"), archived.changedFiles);
        assertTrue(archived.compactedEvents > 0);
        assertTrue(archived.report().contains("-old\n+new\n"));
        assertFalse(archived.resumePrompt().contains("-old\n+new\n"));
        assertTrue(restored.qualityReport().contains("Инструмент · read_file × 80"));
        assertTrue(restored.qualityReport().contains("read_file · src/a × 79"));
        ByteArrayOutputStream export = new ByteArrayOutputStream();
        restored.export(export);
        assertEquals(1, new JSONObject(export.toString(StandardCharsets.UTF_8.name())).getJSONArray("missions").length());
        restored.clear();
        assertTrue(new MissionStore(file).list().isEmpty());
    }

    @Test public void oldLedgerMigratesWithoutLabelingEstimatedUsageAsExact() {
        MemoryFile file = new MemoryFile();
        file.bytes = ("{\"missions\":[{\"id\":\"legacy\",\"status\":\"выполняется\",\"goal\":\"Задача\","
                + "\"tokens\":123,\"calls\":4}],\"selected\":\"legacy\"}").getBytes(StandardCharsets.UTF_8);
        MissionStore store = new MissionStore(file);
        store.recoverInterrupted();
        MissionStore.Mission mission = store.selected();
        assertEquals("legacy", mission.id);
        assertEquals("Задача", mission.goal);
        assertEquals(MissionStore.REVIEW, mission.status);
        assertEquals(123, mission.legacyTokenTotal);
        assertEquals(0, mission.tokens);
        assertEquals(4, mission.calls);
    }

    @Test public void developerPlanAndProjectSurviveInterruptionWithoutReplayingPendingWrites() throws Exception {
        MemoryFile file = new MemoryFile();
        MissionStore store = new MissionStore(file);
        String goal = "Исходная задача\n" + "а".repeat(18_000) + "\nВажное последнее требование";
        MissionStore.Mission mission = store.begin(goal, "ai_flex", "model", "", true, "first");
        assertEquals(MissionStore.STARTED, mission.phaseStatus.get(MissionStore.ANALYSIS));
        store.plan(new JSONObject().put("analysis", "Исходники Java").put("plan", "Проверить и исправить README")
                .put("deliverable", "project"));
        store.selectProject("second");
        store.recordPhase(MissionStore.EXECUTION, MissionStore.STARTED);
        String write = store.startAction("project_write", "README.md", true);
        store.finishAction(write, MissionStore.SUCCEEDED, "Сохранено", true, "+Инструкция", "Добавление инструкции");
        String unresolved = store.startAction("github_create_branch", "owner/repo · feature/check", true);

        MissionStore restored = new MissionStore(file);
        restored.recoverInterrupted();
        MissionStore.Mission recovered = restored.find(mission.id);
        assertTrue(recovered.developerMode);
        assertEquals("second", recovered.projectId);
        assertEquals("Проверить и исправить README", recovered.plan);
        assertEquals("project", recovered.deliverable);
        assertTrue(recovered.projectFilesChanged);
        assertEquals(MissionStore.SUCCEEDED, recovered.phaseStatus.get(MissionStore.PLAN));
        assertEquals(MissionStore.INTERRUPTED, recovered.phaseStatus.get(MissionStore.EXECUTION));
        assertTrue(recovered.resumePrompt().contains("Важное последнее требование"));
        assertTrue(recovered.events.stream().anyMatch(event -> write.equals(event.id)
                && "Добавление инструкции".equals(event.reason)));
        assertTrue(recovered.events.stream().anyMatch(event -> unresolved.equals(event.id)
                && MissionStore.UNKNOWN.equals(event.outcome)));
        assertThrows(IllegalStateException.class, () -> restored.resume(mission.id, "ai_flex", "model"));
    }

    @Test public void pendingDiagnosticRequiresReviewAndOldResultDoesNotVerifyLaterChanges() {
        MemoryFile file = new MemoryFile();
        MissionStore store = new MissionStore(file);
        MissionStore.Mission mission = store.begin("Проверить проект", "ai_flex", "model", "", true, "project");
        long priorCheck = System.currentTimeMillis() - 1;
        String write = store.startAction("project_edit", "Main.java", true);
        store.finishAction(write, MissionStore.SUCCEEDED, "Исправлено", true);
        assertFalse(store.recordDiagnostic("prior-job", priorCheck, MissionStore.SUCCEEDED));
        assertFalse(store.active().diagnosticCompleted);

        store.recordPhase(MissionStore.VERIFICATION, MissionStore.STARTED);
        store.pendingDiagnostic("running-job");
        MissionStore restored = new MissionStore(file);
        restored.recoverInterrupted();
        MissionStore.Mission recovered = restored.find(mission.id);
        assertEquals(MissionStore.REVIEW, recovered.status);
        assertEquals("running-job", recovered.pendingDiagnosticId);
        assertEquals(MissionStore.INTERRUPTED, recovered.phaseStatus.get(MissionStore.VERIFICATION));
        assertThrows(IllegalStateException.class, () -> restored.resume(mission.id, "ai_flex", "model"));
        restored.resume(mission.id, "ai_flex", "model", true);
        assertTrue(restored.active().pendingDiagnosticId.isEmpty());
    }

    @Test public void aDifferentCommandVersionOrStaleReceiptCannotSettleAFailedProjectTest() throws Exception {
        MissionStore store = new MissionStore(new MemoryFile());
        store.begin("Проверить проект","ai_flex","m","",true,"counter");
        String action = store.startAction("project_edit","counter/counter.py",true);
        store.finishAction(action,MissionStore.SUCCEEDED,"Применена правка",true);
        long after = System.currentTimeMillis() + 10;
        String subject = "python3 -m unittest";
        org.json.JSONObject receipt = new org.json.JSONObject().put("project_check",true).put("status","EXITED")
                .put("snapshot_sha256","abababababababababababababababababababababababababababababababab")
                .put("directory","counter").put("command",subject).put("started_at",after).put("finished_at",after+3).put("exit_code",1);
        assertTrue(store.recordDiagnostic("failed",after,MissionStore.FAILED,receipt,true));
        assertTrue(store.active().hasOutstandingDiagnostics());
        receipt.put("exit_code",0).put("started_at",after+1);
        store.recordDiagnostic("older",after+1,MissionStore.SUCCEEDED,receipt,false);
        assertTrue(store.active().hasOutstandingDiagnostics());
        receipt.put("started_at",after+4).put("finished_at",after+6).put("command","python3 --version").put("project_check",false);
        assertFalse(store.recordDiagnostic("version",after+4,MissionStore.SUCCEEDED,receipt,false));
        receipt.put("project_check",true).put("command","python3 -m py_compile counter.py");
        store.recordDiagnostic("other",after+4,MissionStore.SUCCEEDED,receipt,false);
        assertTrue(store.active().hasOutstandingDiagnostics());
        receipt.put("command",subject).put("directory","different");
        store.recordDiagnostic("other-project",after+4,MissionStore.SUCCEEDED,receipt,false);
        assertTrue(store.active().hasOutstandingDiagnostics());
        receipt.put("directory","counter");
        store.recordDiagnostic("rerun",after+4,MissionStore.SUCCEEDED,receipt,false);
        assertFalse(store.active().hasOutstandingDiagnostics());
        assertEquals(1,store.active().correctedDiagnosticFailures);
    }

    @Test public void onlyOneWorkerCanClaimARunAndAnOldGenerationCannotResume() throws Exception {
        MissionStore store = new MissionStore(new MemoryFile());
        MissionStore.Mission first = store.begin("Задача", "ai_flex", "m");
        assertTrue(store.claim(first));
        java.util.concurrent.FutureTask<Boolean> concurrent = new java.util.concurrent.FutureTask<>(() -> store.claim(first));
        new Thread(concurrent).start();
        assertFalse(concurrent.get());
        store.finish(MissionStore.PAUSED);
        store.release();
        MissionStore.Mission second = store.resume(first.id, "ai_flex", "m");
        assertFalse(first.runId.equals(second.runId));
        assertFalse(store.claim(first));
        assertTrue(store.claim(second));
        store.release();
    }

    @Test public void interruptedWriteIsReconciledWithoutRepeatingIt() {
        MemoryFile disk = new MemoryFile();
        MissionStore store = new MissionStore(disk);
        MissionStore.Mission task = store.begin("Правка", "ai_flex", "m", "", true, "demo");
        String operation = store.startAction("project_edit", "demo/main.js", true);
        store.expectFile("demo", "main.js", "old", "new");
        MissionStore restarted = new MissionStore(disk);
        restarted.recoverInterrupted();
        MissionStore.Mission unknown = restarted.find(task.id);
        restarted.reconcileFile(unknown, "someone else's edit");
        assertTrue(restarted.find(task.id).needsReview());
        restarted.reconcileFile(unknown, "new");
        MissionStore.Mission checked = restarted.find(task.id);
        assertFalse(checked.needsReview());
        assertEquals(MissionStore.PAUSED, checked.status);
        assertTrue(checked.events.stream().anyMatch(e -> e.id.equals(operation) && MissionStore.SUCCEEDED.equals(e.outcome)));
        assertTrue(checked.projectFilesChanged);
        assertFalse(checked.diagnosticCompleted);
    }

    @Test public void processDeathAtApprovalNeverGrantsTheOperation() {
        MemoryFile disk = new MemoryFile();
        MissionStore store = new MissionStore(disk);
        MissionStore.Mission first = store.begin("Правка", "ai_flex", "m");
        String op = store.startAction("project_edit", "demo/test", true);
        store.runtimeState(MissionStore.APPROVAL, "Изменить строку");
        MissionStore restarted = new MissionStore(disk);
        restarted.recoverInterrupted();
        MissionStore.Mission saved = restarted.find(first.id);
        assertEquals(MissionStore.PAUSED, saved.status);
        assertTrue(saved.resumePrompt().contains("Изменить строку"));
        assertTrue(saved.events.stream().anyMatch(e -> e.id.equals(op) && MissionStore.INTERRUPTED.equals(e.outcome)));
    }

    @Test public void closedGroupsAndClarificationSurviveRestartWithoutLeakingOpaqueItemsInExport() throws Exception {
        MemoryFile disk = new MemoryFile();
        MissionStore store = new MissionStore(disk);
        MissionStore.Mission first = store.begin("Исправить", "ai_flex", "m");
        org.json.JSONArray group = new org.json.JSONArray().put(new JSONObject().put("role", "assistant")
                .put("_kentNative", "opaque-signed-items")).put(new JSONObject().put("role", "tool"));
        store.checkpointProtocol(List.of(group));
        store.clarify(first.id, "Сохрани лицензию");
        ByteArrayOutputStream exported = new ByteArrayOutputStream();
        store.export(exported);
        assertFalse(exported.toString(StandardCharsets.UTF_8.name()).contains("opaque-signed-items"));
        MissionStore restored = new MissionStore(disk);
        restored.recoverInterrupted();
        restored.resume(first.id, "ai_flex", "m");
        assertEquals("Сохрани лицензию", restored.instructions());
        assertEquals(group.toString(), restored.protocol().getJSONArray(0).toString());
        restored.finish(MissionStore.PAUSED);
        restored.resume(first.id, "openrouter", "m2");
        assertEquals(0, restored.protocol().length());
    }

    @Test public void corruptedLedgerIsPreservedAndRawExportRemainsAvailable() throws Exception {
        MemoryFile file = new MemoryFile();
        file.bytes = "{broken".getBytes(StandardCharsets.UTF_8);
        MissionStore store = new MissionStore(file);
        assertTrue(store.loadFailed());
        assertThrows(IllegalStateException.class, () -> store.create("Задача", "ai_flex", "m"));
        assertThrows(IllegalStateException.class, store::clear);
        ByteArrayOutputStream exported = new ByteArrayOutputStream();
        store.export(exported);
        assertEquals("{broken", exported.toString(StandardCharsets.UTF_8.name()));
    }
}
