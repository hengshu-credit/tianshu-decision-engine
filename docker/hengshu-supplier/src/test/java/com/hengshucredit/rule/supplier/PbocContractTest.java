package com.hengshucredit.rule.supplier;

import static org.junit.Assert.*;

import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

public class PbocContractTest {
    @Test
    public void goldenScoresAndMissingData() {
        assertEquals("PBOC_DEMO_V1", CreditModel.VERSION);
        assertEquals(
                Integer.valueOf(700),
                CreditModel.score(
                                Map.of("maxOverdueDays", 0, "overdueAccountCount", 0, "badDebt", 0))
                        .score());
        assertEquals(
                Integer.valueOf(665),
                CreditModel.score(
                                Map.of(
                                        "maxOverdueDays",
                                        5,
                                        "overdueAccountCount",
                                        1,
                                        "badDebt",
                                        false))
                        .score());
        assertEquals(
                Integer.valueOf(460),
                CreditModel.score(
                                Map.of(
                                        "maxOverdueDays",
                                        5,
                                        "overdueAccountCount",
                                        2,
                                        "badDebt",
                                        true))
                        .score());
        assertEquals(
                Integer.valueOf(300),
                CreditModel.score(
                                Map.of(
                                        "maxOverdueDays",
                                        9999L,
                                        "overdueAccountCount",
                                        12,
                                        "badDebt",
                                        1))
                        .score());
        var report =
                new HashMap<String, Object>(Map.of("maxOverdueDays", 0, "overdueAccountCount", 0));
        report.put("badDebt", null);
        assertNull(CreditModel.score(report).score());
        assertEquals(java.util.List.of("badDebt"), CreditModel.score(report).missingFields());
        report.put("badDebt", 2);
        assertThrows(IllegalArgumentException.class, () -> CreditModel.score(report));
    }

    @Test
    public void missingReportCanBeChargedOrFree() {
        var paid = CreditModel.scenario("DEMO-PBOC-NO-HIT-1");
        var free = CreditModel.scenario("DEMO-PBOC-NO-HIT-FREE-1");
        assertFalse(paid.found());
        assertTrue(paid.billable());
        assertNull(paid.report());
        assertFalse(free.found());
        assertFalse(free.billable());
        assertTrue(CreditModel.scenario("DEMO-PBOC-FREE-1").found());
    }

    @Test
    public void readsActualImageAndRejectsAnIncompleteHeader() throws Exception {
        for (String path : new String[] {"/fixtures/live.jpg", "/fixtures/id.jpg"}) {
            try (var image = getClass().getResourceAsStream(path)) {
                assertNotNull(image);
                assertTrue(ApplicationMaterials.image(image.readAllBytes()));
            }
        }
        assertFalse(
                ApplicationMaterials.image(
                        new byte[] {(byte) 0xff, (byte) 0xd8, (byte) 0xff, 0, 0, 0, 0, 0}));
        assertThrows(
                IllegalArgumentException.class,
                () -> ApplicationMaterials.checkPath("../contract.pdf"));
        assertThrows(
                IllegalArgumentException.class,
                () -> ApplicationMaterials.checkPath("samples/report.PART"));
    }
}
