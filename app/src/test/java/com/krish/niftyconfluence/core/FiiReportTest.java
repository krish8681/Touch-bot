package com.krish.niftyconfluence.core;

import org.junit.Test;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class FiiReportTest {

    /** Same layout as NSE's fao_participant_oi_DDMMYYYY.csv (title row, header row, then one row per client type). */
    private static final String SAMPLE =
            "\"Participant wise Open Interest (no. of contracts) in Equity Derivatives as on Dec 10, 2026\",,,,,,,,,,,,,,\r\n"
            + "Client Type,Future Index Long,Future Index Short,Future Stock Long,Future Stock Short\t,Option Index Call Long,"
            + "Option Index Put Long,Option Index Call Short,Option Index Put Short,Option Stock Call Long,Option Stock Put Long,"
            + "Option Stock Call Short,Option Stock Put Short,Total Long Contracts\t,Total Short Contracts\t\r\n"
            + "Client,180000,90000,2500000,250000,3000000,2400000,2600000,2900000,900000,400000,500000,300000,9000000,9000000\r\n"
            + "DII,40000,60000,100000,3000000,0,1000,0,0,0,0,0,0,141000,3060000\r\n"
            + "FII,45000,120000,1500000,1400000,500000,600000,450000,550000,100000,90000,95000,80000,2835000,2695000\r\n"
            + "Pro,60000,55000,600000,350000,1500000,1400000,1900000,1500000,300000,200000,280000,250000,4060000,4335000\r\n"
            + "TOTAL,325000,325000,4700000,5000000,5000000,4401000,4950000,4950000,1300000,690000,875000,630000,16036000,19090000\r\n";

    @Test public void readsFiiIndexFuturesAndDate() {
        FiiReport r = FiiReport.parse(SAMPLE);
        assertEquals(45000, r.longs);
        assertEquals(120000, r.shorts);
        assertEquals(-75000, r.net());
        assertEquals(LocalDate.of(2026, 12, 10), r.asOn);
        assertEquals(-1, r.bias());
    }

    @Test public void findsColumnsByNameNotPosition() {
        String moved = "Client Type,Future Index Short,Future Index Long\nFII ,\"1,000\",\"3,000\"\n";
        FiiReport r = FiiReport.parse(moved);
        assertEquals(3000, r.longs);
        assertEquals(1000, r.shorts);
        assertNull(r.asOn);
        assertEquals(1, r.bias());
    }

    @Test public void biasHasNeutralBand() {
        assertEquals(1, FiiReport.bias(110, 90));    // net +10% of total → long
        assertEquals(0, FiiReport.bias(109, 91));    // +9% → neutral
        assertEquals(0, FiiReport.bias(100, 100));
        assertEquals(0, FiiReport.bias(91, 109));
        assertEquals(-1, FiiReport.bias(90, 110));   // −10% → short
        assertEquals(0, FiiReport.bias(0, 0));
    }

    @Test public void rejectsOtherFiles() {
        for (String bad : new String[]{"", "<html>Access Denied</html>", "Client Type,Future Index Long,Future Index Short\nDII,1,2\n"}) {
            try { FiiReport.parse(bad); fail("should reject: " + bad); }
            catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().length() > 0); }
        }
    }

    @Test public void candidatesSkipWeekendsAndHolidays() {
        Set<LocalDate> hol = new HashSet<>(Arrays.asList(LocalDate.of(2026, 12, 25)));
        java.util.function.Predicate<LocalDate> td = d -> MarketClock.weekday(d) && !hol.contains(d);
        // Monday 14 Dec 2026 → Friday 11 Dec first
        List<LocalDate> c = FiiReport.candidates(LocalDate.of(2026, 12, 14), td, 2);
        assertEquals(Arrays.asList(LocalDate.of(2026, 12, 11), LocalDate.of(2026, 12, 10), LocalDate.of(2026, 12, 9)), c);
        // Monday 28 Dec 2026: Fri 25 Dec is a holiday → Thu 24 Dec
        assertEquals(LocalDate.of(2026, 12, 24), FiiReport.candidates(LocalDate.of(2026, 12, 28), td, 0).get(0));
    }

    @Test public void fileNameAndUrls() {
        assertEquals("fao_participant_oi_10122026.csv", FiiReport.fileName(LocalDate.of(2026, 12, 10)));
        assertEquals("https://nsearchives.nseindia.com/content/nsccl/fao_participant_oi_10122026.csv",
                FiiReport.urls(LocalDate.of(2026, 12, 10)).get(0));
    }
}
