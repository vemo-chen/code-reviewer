package com.vemo.codereview.review;

import static org.junit.jupiter.api.Assertions.*;

import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload;
import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload.Change;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.service.ReviewStateFlowAnalyzer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

class ReviewStateFlowAnalyzerTest {
    private final ReviewStateFlowAnalyzer analyzer = new ReviewStateFlowAnalyzer();

    @Test
    void connectsOneWriteToOtherFilesByDifferentSymbolsWithoutRepeatingIt() {
        Change writer = added("A.java", "booking.setPhase(Phase.PAID);");
        Change guard = added("B.java", "if (entry.getPhase() == Phase.PAID) return;");
        Change dispatch = added("C.java", "bus.publish(booking);");
        String output = analyze(writer, guard, dispatch);
        assertTrue(output.contains("共享符号 Phase.PAID"), output);
        assertTrue(output.contains("共享符号 booking（另见 A.java:1）"), output);
        assertTrue(output.contains("C.java:1 [外部副作用]"), output);
        assertEquals(output.indexOf("booking.setPhase"), output.lastIndexOf("booking.setPhase"));
    }

    @Test
    void preservesCompensatingWritesWithoutPullingUnrelatedHunksOrMethodDeclarations() {
        Change writer = patch("A.java", "@@ -0,0 +1,4 @@\n"
            + "+slot.phase = BookingPhase.HELD;\n+gateway.send(slot);\n"
            + "+} catch (Exception ex) {\n+slot.phase = BookingPhase.RELEASED;\n"
            + "@@ -3,0 +8 @@\n+unrelatedClient.send(misc);\n");
        Change guard = added("B.java", "if (data.getPhase() != BookingPhase.APPROVED) return;");
        String output = analyze(writer, guard);
        assertTrue(output.contains("共享符号 BookingPhase"), output);
        assertTrue(output.contains("A.java:1") && output.contains("A.java:4"), output);
        assertFalse(output.contains("unrelatedClient"), output);
        assertEquals("", analyze(guard, added("C.java", "public void setPhase(BookingPhase phase) {")));
    }

    @Test
    void linksAnEnumAcrossFilesAndKeepsNewCoordinatesAndNearbyActions() {
        Change writer = patch("src/Reserve.java", "@@ -7,2 +10,5 @@\n previous();\n-old.setState(Stage.LOST);\n"
            + "+slot.setState(Stage.HELD);\n+bus.publish(slot);\n+} catch (IOException ex) {\n+    retryLater(slot);\n");
        Change reader = patch("src/Dispatch.java", "@@ -30,0 +31,3 @@\n"
            + "+if (entry.getState() == Stage.HELD) {\n+    return;\n+}\n");
        String result = analyze(writer, reader);
        assertTrue(result.contains("共享符号 Stage.HELD"), result);
        assertTrue(result.contains("src/Reserve.java:11 [状态写入] slot.setState(Stage.HELD)"), result);
        assertTrue(result.contains("src/Dispatch.java:31") && result.contains("提前退出"), result);
        assertTrue(result.contains("src/Dispatch.java:32") && result.contains("return;"), result);
        assertTrue(result.contains("src/Reserve.java:12 [外部副作用] bus.publish(slot)"), result);
        assertTrue(result.contains("src/Reserve.java:13 [异常/恢复]"), result);
        assertTrue(result.contains("src/Reserve.java:14") && result.contains("retryLater"), result);
        assertTrue(result.contains("未证实") && result.contains("不能按文件顺序推断执行时序"));
        assertFalse(result.contains("LOST"));
        assertFalse(result.contains("previous"));
        assertEquals(result, analyze(reader, writer));
    }

    @Test
    void matchesBeanAccessorsButDoesNotInferLinksFromGenericSetters() {
        Change one = added("api/Assign.java", "request.setBookingPhase(Phase.NEW);");
        one.setNewFile(true);
        one.setOldPath(null);
        Change two = added("api/Check.java", "if (record.getBookingPhase() != Phase.DONE) return false;");
        String output = analyze(one, two);
        assertTrue(output.contains("共享符号 bookingPhase"), output);
        assertTrue(output.contains("api/Check.java:1"), output);
        assertEquals("", analyze(added("A.java", "item.setState(Alpha.OPEN);"),
            added("B.java", "if (record.getState() == Beta.OPEN) return;")));
        assertEquals("", analyze(one, one));
        assertEquals("", analyze(one, added("Other.java", "int count = 0;")));
    }

    @Test
    void dropsInvalidPatchesBeforeIndexingEvenWhenTheirFirstHunkIsComplete() {
        Change writer = added("A.java", "order.phase = Stage.HELD;");
        String match = "if (order.getPhase() == Stage.HELD) return;";
        Change wrongCount = patch("B.java", "@@ -0,0 +1 @@\n+" + match + "\n@@ -4,0 +8,2 @@\n+work();\n");
        Change contextOnly = patch("C.java", "@@ -1,2 +1 @@\n " + match + "\n-old();\n");
        Change removed = patch("D.java", "@@ -1 +0,0 @@\n-" + match + "\n");
        assertEquals("", analyze(writer, wrongCount, contextOnly, removed, patch("E.java", "broken"),
            patch("F.java", null), patch("G.java", ""), null));
        assertEquals("", analyzer.analyze(null));
        assertEquals("", analyzer.analyze(new ReviewExecutionContext()));
        assertEquals("", analyze());
    }

    @Test
    void onlyAdmitsVisibleAddedOrModifiedJavaSource() {
        Change writer = added("A.java", "order.setState(Phase.NEW);");
        String guard = "if (order.getState() == Phase.NEW) return;";
        List<Change> changes = new ArrayList<>();
        changes.add(writer);
        for (String path : Arrays.asList("Other.ts", "prod.yml", "config/State.java", "src/SettingsConfig.java",
            "target/G.java", "src/generated/A.java", ".hidden/H.java", "../E.java", "/A.java", "secret/A.java",
            "vendor/V.java", "src/credentials.java", "src/name\nX.java")) changes.add(added(path, guard));
        Change generated = added("Generated.java", guard);
        generated.setGeneratedFile(true);
        Change renamed = added("Renamed.java", guard);
        renamed.setRenamedFile(true);
        Change oldName = added("Moved.java", guard);
        oldName.setOldPath("src/Elsewhere.java");
        Change collapsed = added("Collapsed.java", guard);
        collapsed.setCollapsed(true);
        Change large = added("Large.java", guard);
        large.setTooLarge(true);
        Change deleted = added("Deleted.java", guard);
        deleted.setDeletedFile(true);
        Collections.addAll(changes, generated, renamed, oldName, collapsed, large, deleted);
        assertEquals("", analyze(changes.toArray(new Change[0])));
        ReviewExecutionContext restricted = context(writer, added("B.java", guard));
        restricted.setSupportedFileExtensions("kt,js");
        assertEquals("", analyzer.analyze(restricted));
    }

    @Test
    void masksLiteralsCommentsAndPrivateDataBeforeMatchingOrRendering() {
        Change writer = patch("A.java", "@@ -0,0 +1,8 @@\n"
            + "+order.setStage(Stage.HELD); // ignoredMarker\n+/*\n+bus.send(order, hiddenMarker);\n+*/\n"
            + "+bus.send(order, \"a\\\"literalMarker\");\n+order.setAccessToken(privateMarker);\n"
            + "+order.setPassword(valueMarker);\n+order.setApiKey(keyMarker);\n");
        Change reader = added("B.java", "if (order.getStage() == Stage.HELD) return;");
        String output = analyze(writer, reader);
        assertTrue(output.contains("bus.send(order"), output);
        assertFalse(output.contains("Marker"), output);
        assertFalse(output.contains("Token") || output.contains("Password") || output.contains("ApiKey"), output);
        assertEquals("", analyze(reader, added("C.java", "logger.info(\"order.setStage(Stage.HELD);\");")));
        assertEquals("", analyze(reader, added("D.java", "// order.setStage(Stage.HELD);")));
    }

    @Test
    void manyPairsFitTheBudgetWithoutPartialRowsOrOrderDependence() {
        List<Change> changes = new ArrayList<>();
        for (int i = 0; i < 75; i++) {
            changes.add(added("src/Assign" + i + ".java", "value.setState(Mode" + i + ".READY);"));
            changes.add(added("src/Check" + i + ".java", "if (data.getState() == Mode" + i + ".READY) return;"));
        }
        String result = analyze(changes.toArray(new Change[0]));
        assertTrue(result.length() > 1000 && result.length() <= 4500, result);
        assertTrue(result.endsWith(";"));
        Collections.reverse(changes);
        assertEquals(result, analyze(changes.toArray(new Change[0])));
    }

    private String analyze(Change... changes) {
        return analyzer.analyze(context(changes));
    }

    private ReviewExecutionContext context(Change... changes) {
        ReviewExecutionContext context = new ReviewExecutionContext();
        GitLabChangesPayload payload = new GitLabChangesPayload();
        payload.setChanges(Arrays.asList(changes));
        context.setMergeRequestChanges(payload);
        context.setSupportedFileExtensions("java,ts");
        return context;
    }

    private Change added(String path, String line) {
        return patch(path, "@@ -0,0 +1 @@\n+" + line + "\n");
    }

    private Change patch(String path, String diff) {
        Change change = new Change();
        change.setNewPath(path);
        change.setOldPath(path);
        change.setDiff(diff);
        return change;
    }
}
