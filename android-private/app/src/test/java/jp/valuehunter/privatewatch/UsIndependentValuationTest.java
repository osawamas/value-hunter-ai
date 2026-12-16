package jp.valuehunter.privatewatch;

import static org.junit.Assert.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class UsIndependentValuationTest {
    @Test public void verifiesGrowthWithoutBookValueAndKeepsCashDeteriorationOut() throws Exception {
        var day = LocalDate.parse("2026-12-03");
        var period = new JSONObject().put("filed", "2026-11-11").put("end", "2026-09-30");
        var eps = new JSONObject(period.toString()).put("value", "6")
                .put("series", new JSONArray().put("6").put("4").put("3.5"));
        var cash = new JSONObject(period.toString()).put("value", "140").put("prior", "120");
        var row = new JSONObject().put("symbol", "TEST").put("exchange", "NYSE").put("cik", 1)
                .put("independent_facts", new JSONObject().put("eps", eps).put("cash_flow", cash));
        var price = BigDecimal.valueOf(39);
        var stage = new UsIndependentValuation.Stage(new JSONArray().put(row), Map.of("TEST", price), day, Map.of());
        assertNull(stage.evaluate(row, price, day, null, true, false, Double.NaN, true, true, false).decision());
        var decision = stage.evaluate(row, price, day, null).decision();
        assertEquals("growing_eps_and_cash", decision.route());
        assertEquals(1, decision.ceiling());
        cash.put("value", "119");
        assertNull(stage.evaluate(row, price, day, null).decision());
        cash.put("value", "140").put("fcf", "-1");
        assertNull(stage.evaluate(row, price, day, null).decision());
    }

    @Test public void minimumEpsCanAssessWithoutCashAndRaiseTiersWithCorroboration() throws Exception {
        var day = LocalDate.parse("2026-12-03");
        var common = new JSONObject().put("filed", "2026-11-11").put("end", "2026-09-30");
        var eps = new JSONObject(common.toString()).put("value", "5")
                .put("series", new JSONArray().put("5").put("4").put("4"));
        var issuer = new JSONObject().put("symbol", "TEST").put("exchange", "NYSE").put("cik", 1);
        var facts = new JSONObject().put("eps", eps);
        issuer.put("independent_facts", facts);
        var price = BigDecimal.TEN;
        var stage = new UsIndependentValuation.Stage(new JSONArray().put(issuer), Map.of("TEST", price), day, Map.of());
        assertNull(stage.evaluate(issuer, price, day, null, true, false, Double.NaN, true, false, true).decision());
        var decision = stage.evaluate(issuer, price, day, null).decision();
        assertEquals("stable_reported_eps", decision.route());
        assertEquals(1, decision.ceiling());
        var cash = new JSONObject(common.toString()).put("shares", "100").put("value", "380")
                .put("prior", "350").put("fcf", "260").put("sound_balance", true);
        facts.put("cash_flow", cash);
        var supported = stage.evaluate(issuer, price, day, null);
        assertEquals(3, new UsIndependentValuation.Audit().record("TEST", supported, true)
                .level(ValueAlertMeter.DEFAULT));
        cash.put("fcf", "210");
        assertEquals(2, stage.evaluate(issuer, price, day, null).decision().ceiling());
        cash.put("value", "-5");
        assertNull(stage.evaluate(issuer, price, day, null).decision());
        assertFalse(stage.evaluate(issuer, price, day, day.minusDays(1)).assessed());
    }

    @Test public void verifiedPriceAndOperatingImprovementCanAssessWithoutSharesOrPeers() throws Exception {
        var day = LocalDate.parse("2026-12-03");
        var metric = new JSONObject().put("filed", "2026-11-11").put("end", "2026-09-30")
                .put("prior_end", "2025-09-30").put("accession", "0000000001-26-000001");
        var cash = new JSONObject(metric.toString()).put("value", 125).put("prior", 100);
        var sales = new JSONObject(metric.toString()).put("value", 1020).put("prior", 1000);
        var row = new JSONObject().put("symbol", "TEST").put("exchange", "NYSE").put("cik", 1)
                .put("independent_only", true).put("market_only", true)
                .put("independent_facts", new JSONObject().put("cash_flow", cash).put("sales", sales));
        var rows = new JSONArray().put(row);
        var prices = Map.of("TEST", BigDecimal.TEN);
        var fx = new UsScreen.Fx(day, 150);
        var history = new JSONObject().put("date", day.toString()).put("benchmark", "IWV")
                .put("one_year_price_ratio", new JSONObject().put("TEST", new JSONArray().put("10").put(".75")));
        var before = new JSONObject(history.toString()).put("disable_minimum_evidence", true);
        assertEquals(0, UsDeviceFinancials.screen(day, UsDoltCloses.SOURCE, "a".repeat(64),
                rows, prices, fx, Map.of(), before).getJSONObject("reference_screen")
                .getJSONObject("diagnostics").getInt("total_assessed"));
        var after = UsDeviceFinancials.screen(day, UsDoltCloses.SOURCE, "a".repeat(64),
                rows, prices, fx, Map.of(), history).getJSONObject("reference_screen");
        var diagnostics = after.getJSONObject("diagnostics");
        assertEquals(1, diagnostics.getInt("total_assessed"));
        assertEquals(1, diagnostics.getJSONObject("us_independent_valuation").getJSONObject("formal_cheap")
                .getInt("share_independent_operating_divergence"));
        assertEquals(1, diagnostics.getJSONArray("flexible_tiers").getInt(0));
        assertEquals(0, UsDeviceFinancials.screen(day, UsDoltCloses.SOURCE, "a".repeat(64),
                rows, prices, fx, Map.of("TEST", day.minusMonths(4)), history).getJSONObject("reference_screen")
                .getJSONObject("diagnostics").getInt("total_assessed"));
        // Exercise the production history parser and formal valuation together.
        for (String ratio : java.util.List.of(".01", ".20", ".349", ".35", ".80", ".81", "0", "-.1")) {
            var trial = new JSONObject(history.toString());
            trial.getJSONObject("one_year_price_ratio").put("TEST", new JSONArray().put("10").put(ratio));
            var result = UsDeviceFinancials.screen(day, UsDoltCloses.SOURCE, "a".repeat(64),
                    rows, prices, fx, Map.of(), trial).getJSONObject("reference_screen").getJSONObject("diagnostics");
            boolean expected = new BigDecimal(ratio).signum() > 0
                    && new BigDecimal(ratio).compareTo(new BigDecimal(".80")) <= 0;
            assertEquals("history ratio " + ratio, expected ? 1 : 0, result.getInt("total_assessed"));
            if (expected) {
                assertEquals(1, result.getJSONObject("us_independent_valuation").getJSONObject("formal_cheap")
                        .getInt("share_independent_operating_divergence"));
                assertEquals(1, result.getJSONArray("flexible_tiers").getInt(0));
            }
        }
        var deep = new JSONObject(history.toString());
        deep.getJSONObject("one_year_price_ratio").put("TEST", new JSONArray().put("10").put(".20"));
        assertEquals(0, UsDeviceFinancials.screen(day, UsDoltCloses.SOURCE, "a".repeat(64),
                rows, prices, fx, Map.of("TEST", day.minusMonths(4)), deep).getJSONObject("reference_screen")
                .getJSONObject("diagnostics").getInt("total_assessed"));
        var mismatch = new JSONObject(deep.toString());
        mismatch.getJSONObject("one_year_price_ratio").put("TEST", new JSONArray().put("9.99").put(".20"));
        assertEquals(0, UsDeviceFinancials.screen(day, UsDoltCloses.SOURCE, "a".repeat(64),
                rows, prices, fx, Map.of(), mismatch).getJSONObject("reference_screen")
                .getJSONObject("diagnostics").getInt("total_assessed"));
        cash.put("value", 90);
        assertEquals(0, UsDeviceFinancials.screen(day, UsDoltCloses.SOURCE, "a".repeat(64),
                rows, prices, fx, Map.of(), deep).getJSONObject("reference_screen")
                .getJSONObject("diagnostics").getInt("total_assessed"));
        assertEquals(0, UsDeviceFinancials.screen(day, UsDoltCloses.SOURCE, "a".repeat(64),
                rows, prices, fx, Map.of(), history).getJSONObject("reference_screen")
                .getJSONObject("diagnostics").getInt("total_assessed"));
    }

    @Test public void missingParentEquityAndSalesDoNotDiscardCashFlow() throws Exception {
        var day = LocalDate.parse("2026-12-03");
        var filing = "0000000001-26-000001";
        var current = new JSONObject().put("start", "2025-10-01").put("end", "2026-09-30")
                .put("filed", "2026-11-11").put("accn", filing).put("form", "10-K").put("val", 120);
        var prior = new JSONObject(current.toString()).put("start", "2024-10-01").put("end", "2025-09-30");
        var instant = new JSONObject(current.toString());
        instant.remove("start");
        var assets = new JSONObject(instant.toString()).put("val", 200);
        var liabilities = new JSONObject(instant.toString()).put("val", 50);
        var capex = new JSONObject(current.toString()).put("val", 20);
        var gaap = new JSONObject().put("NetCashProvidedByUsedInOperatingActivities", units("USD", current, prior))
                .put("PaymentsToAcquirePropertyPlantAndEquipment", units("USD", capex))
                .put("Assets", units("USD", assets)).put("Liabilities", units("USD", liabilities));
        var dei = new JSONObject().put("EntityCommonStockSharesOutstanding",
                units("shares", new JSONObject(instant.toString()).put("val", 100)));
        var payload = new JSONObject().put("cik", 1).put("facts", new JSONObject().put("us-gaap", gaap).put("dei", dei));
        var target = new JSONObject().put("symbol", "TEST").put("exchange", "NYSE").put("cik", 1);
        var fetched = UsDeviceFinancials.assessFetch(target, payload, day);
        assertEquals("parent_equity_missing", fetched.hold());
        var row = fetched.row().put("sec_sic", "3571");
        assertTrue(row.optBoolean("independent_only"));
        assertEquals("100", row.getJSONObject("independent_facts").getJSONObject("cash_flow").getString("fcf"));
        var prices = Map.of("TEST", BigDecimal.valueOf(4));
        var rows = new JSONArray().put(row);
        var fx = new UsScreen.Fx(day, 150);
        var assessed = UsDeviceFinancials.screen(day, UsDoltCloses.SOURCE, "a".repeat(64), rows, prices, fx, Map.of())
                .getJSONObject("reference_screen").getJSONObject("diagnostics");
        assertEquals(1, assessed.getInt("total_assessed"));
        var heldThenPromoted = new JSONObject(row.toString()).put("market_only", false)
                .put("share_date", "2026-09-30").put("shares", "100").put("profit", "-20").put("equity", "200");
        var unassessed = new JSONObject().put("symbol", "WAIT").put("exchange", "NYSE").put("cik", 2)
                .put("market_only", true).put("independent_only", true);
        var mixedRows = new JSONArray().put(heldThenPromoted).put(unassessed);
        var mixedPrices = Map.of("TEST", BigDecimal.valueOf(4), "WAIT", BigDecimal.TEN);
        var mixed = UsDeviceFinancials.screen(day, UsDoltCloses.SOURCE, "a".repeat(64), mixedRows,
                mixedPrices, fx, Map.of()).getJSONObject("reference_screen").getJSONObject("diagnostics");
        assertEquals(2, mixed.getInt("financial_records"));
        assertEquals(1, mixed.getInt("partial_within_budget"));
        assertEquals(1, mixed.getInt("partial_insufficient"));
        assertEquals(0, mixed.getInt("unusable_financials"));
        assertEquals(0, mixed.getInt("non_positive_profit_only"));
        assertEquals(1, assessed.getJSONObject("us_independent_valuation").getJSONObject("formal_added").getInt("free_cash_flow"));
        var splitHeld = UsDeviceFinancials.screen(day, UsDoltCloses.SOURCE, "a".repeat(64), rows, prices, fx,
                Map.of("TEST", day.minusDays(1))).getJSONObject("reference_screen").getJSONObject("diagnostics");
        assertEquals(0, splitHeld.getInt("total_assessed"));
        var financial = UsDeviceFinancials.screen(day, UsDoltCloses.SOURCE, "a".repeat(64),
                new JSONArray().put(row.put("sec_sic", "6021")), prices, fx, Map.of())
                .getJSONObject("reference_screen").getJSONObject("diagnostics");
        assertEquals(0, financial.getInt("total_assessed"));
        assertEquals(1, financial.getJSONObject("us_independent_valuation").getInt("provisional_symbols"));
    }

    @Test public void peerAgreementResolvesProvisionalMetricsOnSameSnapshot() throws Exception {
        var day = LocalDate.parse("2026-12-03");
        var rows = new JSONArray();
        var prices = new java.util.HashMap<String, BigDecimal>();
        for (int i = 1; i <= 7; i++) {
            rows.put(issuer("PEER" + i, i));
            prices.put("PEER" + i, BigDecimal.valueOf(20 + i));
        }
        var cheap = issuer("CHEAP", 20);
        var expensive = issuer("HIGH", 21);
        rows.put(cheap).put(expensive);
        prices.put("CHEAP", BigDecimal.valueOf(3));
        prices.put("HIGH", BigDecimal.valueOf(50));
        var stage = new UsIndependentValuation.Stage(rows, prices, day, Map.of());
        var low = stage.evaluate(cheap, prices.get("CHEAP"), day, null);
        assertEquals("combined_metrics", low.decision().route());
        assertTrue(low.decision().cheap());
        assertTrue(low.detail().has("peer_value_range_usd"));
        var high = stage.evaluate(expensive, prices.get("HIGH"), day, null);
        assertEquals("peer_non_match", high.decision().route());
        assertFalse(high.decision().cheap());
        assertNull(stage.evaluate(cheap.put("sec_sic", "6021"), prices.get("CHEAP"), day, null).decision());
        assertFalse(stage.evaluate(cheap, prices.get("CHEAP"), day, day.minusDays(1)).assessed());
    }

    @Test public void multipleShareClassesDoNotInflatePeerCounts() throws Exception {
        var day = LocalDate.parse("2026-12-03");
        var rows = new JSONArray();
        var prices = new java.util.HashMap<String, BigDecimal>();
        for (int i = 1; i <= 6; i++) {
            rows.put(issuer("CLASS" + i, 1));
            prices.put("CLASS" + i, BigDecimal.TEN);
        }
        var subject = issuer("SUBJECT", 2);
        prices.put("SUBJECT", BigDecimal.valueOf(3));
        var stage = new UsIndependentValuation.Stage(rows.put(subject), prices, day, Map.of());
        assertNull(stage.evaluate(subject, prices.get("SUBJECT"), day, null).decision());
    }

    @Test public void aLossRequiresCashConversionAndAnIndependentDiscount() throws Exception {
        var metrics = new JSONObject()
                .put("operating_cash_flow", new JSONObject().put("multiple", 8.33))
                .put("free_cash_flow", new JSONObject().put("multiple", 12.5))
                .put("price_sales", new JSONObject().put("multiple", .85));
        assertTrue(UsIndependentValuation.Stage.lossCashDiscount(metrics));
        metrics.remove("price_sales");
        assertFalse(UsIndependentValuation.Stage.lossCashDiscount(metrics));
        metrics.put("book_value", new JSONObject().put("multiple", .7));
        metrics.getJSONObject("free_cash_flow").put("multiple", 13);
        assertFalse(UsIndependentValuation.Stage.lossCashDiscount(metrics));
    }

    @Test public void turnaroundRequiresVerifiedFreeCashFlowImprovement() throws Exception {
        var day = LocalDate.parse("2026-12-03");
        var sales = new JSONObject().put("profit", "-5").put("prior_profit", "-10")
                .put("value", "1000").put("prior", "950");
        var cash = new JSONObject().put("value", "80").put("prior", "65")
                .put("fcf", "70").put("prior_fcf", "55").put("shares", "100").put("sound_balance", true);
        assertEquals("narrowing_loss_fcf", UsIndependentValuation.Stage.recoveryRoute(
                null, sales, cash, BigDecimal.valueOf(4), day, null));
        cash.remove("prior_fcf");
        assertNull(UsIndependentValuation.Stage.recoveryRoute(null, sales, cash, BigDecimal.valueOf(4), day, null));
        cash.put("prior_fcf", "65");
        sales.put("prior_profit", "20").put("accession", "filing").put("end", "2026-09-30");
        var eps = new JSONObject().put("series", new JSONArray(java.util.List.of("-1", "2", "3")))
                .put("accession", "filing").put("end", "2026-09-30").put("filed", "2026-11-01");
        assertEquals("normalized_earnings_recovery", UsIndependentValuation.Stage.recoveryRoute(
                eps, sales, cash, BigDecimal.valueOf(4), day, null));
        assertNull(UsIndependentValuation.Stage.recoveryRoute(eps, sales, cash, BigDecimal.valueOf(4), day, day.minusDays(1)));
    }

    @Test public void pairedOperatingEvidenceUsesMatchedPeriodsAndVerifiedHistory() throws Exception {
        var day = LocalDate.parse("2026-12-03");
        var row = issuer("TEST", 1);
        var inputs = row.getJSONObject("independent_facts");
        inputs.remove("book");
        var cash = inputs.getJSONObject("cash_flow").put("sound_balance", true).put("value", "55").put("prior", "54").put("fcf", "52");
        var sales = inputs.getJSONObject("sales").put("profit", "-40").put("value", "1600").put("prior", "1500");
        for (var metric : java.util.List.of(cash, sales)) {
            metric.put("accession", "verified-filing").put("start", "2025-10-01")
                    .put("prior_start", "2024-10-01").put("prior_end", "2025-09-30");
        }
        var price = BigDecimal.valueOf(5);
        var stage = new UsIndependentValuation.Stage(new JSONArray().put(row), Map.of("TEST", price), day, Map.of());
        assertNull(stage.evaluate(row, price, day, null, false, false).decision());
        assertEquals("paired_operating_discount", stage.evaluate(row, price, day, null).decision().route());
        assertNull(stage.evaluate(row, price, day, day.minusDays(1)).decision());
        sales.remove("profit");
        var missingProfit = stage.evaluate(row, price, day, null).decision();
        assertEquals("operating_without_reported_profit", missingProfit.route());
        assertEquals(1, missingProfit.ceiling());
        assertNull(stage.evaluate(row, price, day, day.minusDays(1)).decision());
        sales.put("profit", "-40");
        cash.put("value", "90").put("prior", "95").put("fcf", "35");
        assertNull(stage.evaluate(row, price, day, null, true, false).decision());
        assertEquals("paired_operating_history", stage.evaluate(row, price, day, null, true, true).decision().route());
        sales.put("prior_start", "2024-10-02");
        assertNull(stage.evaluate(row, price, day, null, true, true).decision());
    }

    @Test public void negativeEquityRequiresCurrentOperatingEvidenceAndCapsTheTier() throws Exception {
        var day = LocalDate.parse("2026-12-03");
        var row = issuer("TEST", 1).put("equity", "-50").put("profit", "60");
        var facts = row.getJSONObject("independent_facts");
        facts.getJSONObject("book").put("value", "-50");
        var cash = facts.getJSONObject("cash_flow").put("accession", "same-filing")
                .put("prior", "95").put("fcf", "80");
        var sales = facts.getJSONObject("sales").put("accession", "same-filing");
        facts.put("eps", new JSONObject().put("end", "2026-09-30").put("filed", "2026-11-01")
                .put("value", "0.60").put("series", new JSONArray().put("0.60").put("0.55").put("0.50")));
        var price = BigDecimal.valueOf(5);
        var stage = new UsIndependentValuation.Stage(new JSONArray().put(row), Map.of("TEST", price), day, Map.of());
        var decision = stage.evaluate(row, price, day, null).decision();
        assertEquals("negative_equity_operating_discount", decision.route());
        assertEquals(1, decision.ceiling());
        sales.put("accession", "another-filing");
        assertNull(stage.evaluate(row, price, day, null).decision());
        sales.put("accession", "same-filing");
        cash.put("fcf", "-1");
        assertNull(stage.evaluate(row, price, day, null).decision());
        cash.put("fcf", "80");
        assertNull(stage.evaluate(row, price, day, day.minusDays(1)).decision());
    }

    @Test public void lossWithDeepBookDiscountAndGrowingCashDoesNotRequireFcf() throws Exception {
        var row = issuer("ASSET", 123).put("profit", "-1");
        var inputs = row.getJSONObject("independent_facts");
        inputs.getJSONObject("book").put("sound_balance", true);
        var cash = inputs.getJSONObject("cash_flow").put("sound_balance", true).put("prior", "80");
        var day = LocalDate.parse("2026-12-10");
        var price = new BigDecimal("3");
        var stage = new UsIndependentValuation.Stage(new JSONArray().put(row), java.util.Map.of("ASSET", price),
                day, java.util.Map.of());
        assertEquals("loss_operating_asset_discount", stage.evaluate(row, price, day, null).decision().route());
        cash.put("fcf", "-1");
        assertNull(stage.evaluate(row, price, day, null).decision());
        cash.remove("fcf");
        assertNull(stage.evaluate(row, price, day, day.minusDays(1)).decision());
    }

    @Test public void recurringCashDiscountKeepsBookPremiumVisibleAndRejectsWeakBalance() throws Exception {
        var row = issuer("CASH", 124);
        var facts = row.getJSONObject("independent_facts");
        facts.getJSONObject("book").put("value", "350");
        var cash = facts.getJSONObject("cash_flow").put("value", "140").put("prior", "130")
                .put("fcf", "125").put("prior_fcf", "110").put("accession", "annual");
        facts.getJSONObject("sales").put("prior_profit", "90").put("accession", "annual");
        var balance = new JSONObject(cash.toString()).put("sound_balance", true).put("net_cash_floor", "-100");
        facts.put("cash", balance);
        var day = LocalDate.parse("2026-12-10");
        var price = new BigDecimal("10");
        var stage = new UsIndependentValuation.Stage(new JSONArray().put(row), java.util.Map.of("CASH", price),
                day, java.util.Map.of());
        var decision = stage.evaluate(row, price, day, null).decision();
        assertEquals("repeatable_cash_discount", decision.route());
        assertTrue(decision.evidence().contains("PBRは高水準"));
        cash.put("prior_fcf", "-1");
        assertNull(stage.evaluate(row, price, day, null).decision());
        cash.put("prior_fcf", "110");
        balance.put("net_cash_floor", "-500");
        assertNull(stage.evaluate(row, price, day, null).decision());
        balance.put("net_cash_floor", "-100");
        assertNull(stage.evaluate(row, price, day, day.minusDays(1)).decision());
    }

    @Test public void recurringOperatingLossAndSalesPremiumDoNotNeedBookOrFcf() throws Exception {
        var row = issuer("LOSS", 125);
        var facts = row.getJSONObject("independent_facts");
        facts.remove("book");
        var cash = facts.getJSONObject("cash_flow").put("value", "-150").put("prior", "-100");
        var sales = facts.getJSONObject("sales").put("prior", "1200")
                .put("profit", "-150").put("prior_profit", "-100");
        for (var metric : java.util.List.of(cash, sales)) {
            metric.put("accession", "annual").put("start", "2025-10-01")
                    .put("prior_start", "2024-10-01").put("prior_end", "2025-09-30");
        }
        var day = LocalDate.parse("2026-12-10");
        var price = new BigDecimal("60");
        var stage = new UsIndependentValuation.Stage(new JSONArray().put(row), Map.of("LOSS", price), day, Map.of());
        var decision = stage.evaluate(row, price, day, null).decision();
        assertEquals("persistent_cash_burn_sales_premium", decision.route());
        assertFalse(decision.cheap());
        sales.put("prior", "800");
        assertNull(stage.evaluate(row, price, day, null).decision());
        sales.put("prior", "1200").put("shares", "101");
        assertNull(stage.evaluate(row, price, day, null).decision());
        cash.remove("shares");
        assertEquals("persistent_cash_burn_sales_premium", stage.evaluate(row, price, day, null).decision().route());
        sales.remove("shares");
        assertNull(stage.evaluate(row, price, day, null).decision());
    }

    @Test public void severeSalesPremiumWithWorseningCashBurnAllowsModestGrowth() throws Exception {
        var row = issuer("BURN", 126);
        var inputs = row.getJSONObject("independent_facts");
        inputs.remove("book");
        var cash = inputs.getJSONObject("cash_flow").put("value", "-150").put("prior", "-100");
        var sales = inputs.getJSONObject("sales").put("prior", "980")
                .put("profit", "-150").put("prior_profit", "-100");
        for (var metric : java.util.List.of(cash, sales)) {
            metric.put("accession", "annual").put("start", "2025-10-01")
                    .put("prior_start", "2024-10-01").put("prior_end", "2025-09-30");
        }
        var day = LocalDate.parse("2026-12-10");
        var price = new BigDecimal("151");
        var stage = new UsIndependentValuation.Stage(new JSONArray().put(row), Map.of("BURN", price), day, Map.of());
        assertEquals("worsening_cash_burn_premium", stage.evaluate(row, price, day, null).decision().route());
        cash.put("value", "-90");
        assertNull(stage.evaluate(row, price, day, null).decision());
        cash.put("value", "-150");
        sales.put("prior", "890");
        assertNull(stage.evaluate(row, price, day, null).decision());
    }

    @Test public void cashDiscountUsesPostSplitSharesAndShowsCashBurnSeparately() throws Exception {
        var liquid = new JSONObject().put("accession", "quarter").put("end", "2026-09-30")
                .put("filed", "2026-11-01").put("shares", "100").put("net_cash_floor", "1600")
                .put("sound_balance", true);
        var burn = new JSONObject().put("end", "2025-12-31").put("filed", "2026-03-01")
                .put("value", "-300").put("prior", "-400").put("shares", "1000");
        var day = LocalDate.parse("2026-12-11");
        var split = LocalDate.parse("2026-05-01");
        var detail = new JSONObject();
        var assessment = UsIndependentValuation.Stage.cashAfterOperatingReserve(
                liquid, null, burn, BigDecimal.TEN, day, split, detail);
        assertEquals("cash_after_operating_reserve", assessment.route());
        assertTrue(assessment.evidence().contains("資金流出"));
        assertEquals(400, detail.getJSONObject("cash_reserve_evidence").getInt("operating_reserve"));
        assertNull(UsIndependentValuation.Stage.cashAfterOperatingReserve(
                liquid, null, burn, BigDecimal.TEN, day, day.minusDays(1), new JSONObject()));
        liquid.put("preferred", true);
        assertNull(UsIndependentValuation.Stage.cashAfterOperatingReserve(
                liquid, null, burn, BigDecimal.TEN, day, split, new JSONObject()));
        liquid.remove("preferred");
        burn.remove("prior");
        assertNull(UsIndependentValuation.Stage.cashAfterOperatingReserve(
                liquid, null, burn, BigDecimal.TEN, day, split, new JSONObject()));
    }

    @Test public void sustainedCashYieldSurvivesLossButRequiresComparableAnnualFacts() throws Exception {
        var row = issuer("CASH", 101).put("profit", "-10").put("equity", "-5");
        var facts = new JSONObject().put("filed", "2026-03-01").put("accession", "0000000101-26-000001")
                .put("start", "2025-01-01").put("end", "2025-12-31")
                .put("prior_start", "2024-01-01").put("prior_end", "2024-12-31")
                .put("shares", "100").put("value", "300").put("prior", "300")
                .put("fcf", "220").put("prior_fcf", "200");
        row.put("independent_facts", new JSONObject().put("cash_flow", facts));
        var day = LocalDate.parse("2026-12-11");
        var stage = new UsIndependentValuation.Stage(new JSONArray().put(row), Map.of("CASH", BigDecimal.TEN),
                day, Map.of());
        var accepted = stage.evaluate(row, BigDecimal.TEN, day, null);
        assertEquals("sustained_cash_yield", accepted.decision().route());
        assertTrue(accepted.detail().getJSONObject("sustained_cash_yield").getBoolean("risk"));
        assertNull(stage.evaluate(row, BigDecimal.TEN, day, LocalDate.parse("2026-01-01")).decision());
        facts.put("prior_fcf", "199");
        assertNull(stage.evaluate(row, BigDecimal.TEN, day, null).decision());
        facts.put("prior_fcf", "200").put("prior_end", "2024-09-30");
        assertNull(stage.evaluate(row, BigDecimal.TEN, day, null).decision());
    }

    @Test public void annualSalesPremiumRequiresTwoVerifiedLossesAndNoContraryDiscount() throws Exception {
        var sales = new JSONObject().put("filed", "2026-03-01").put("accession", "0000000101-26-000001")
                .put("start", "2025-01-01").put("end", "2025-12-31")
                .put("prior_start", "2024-01-01").put("prior_end", "2024-12-31")
                .put("shares", "100").put("value", "180").put("prior", "200")
                .put("profit", "-10").put("prior_profit", "-15");
        var cash = new JSONObject(sales.toString()).put("value", "-8").put("prior", "-12")
                .put("fcf", "-10").put("prior_fcf", "-15");
        var day = LocalDate.parse("2026-12-14");
        var detail = new JSONObject();
        var decision = UsIndependentValuation.Stage.annualOperatingValue(new JSONObject(), sales, cash,
                BigDecimal.TEN, day, null, true, true, true, true, detail);
        assertEquals("annual_sales_premium_with_burn", decision.route());
        assertFalse(decision.cheap());
        assertTrue(detail.getJSONObject("annual_operating_value").getBoolean("risk"));
        assertNull(UsIndependentValuation.Stage.annualOperatingValue(new JSONObject(), sales, cash,
                BigDecimal.TEN, day, null, true, true, false, true, new JSONObject()));
        cash.remove("prior_fcf");
        assertNull(UsIndependentValuation.Stage.annualOperatingValue(new JSONObject(), sales, cash,
                BigDecimal.TEN, day, null, true, true, true, true, new JSONObject()));
    }

    @Test public void bookSensitivityRequiresCashSupportForFormalDecision() throws Exception {
        var day = LocalDate.parse("2026-12-14");
        var book = new JSONObject().put("end", "2026-09-30").put("filed", "2026-11-01")
                .put("accession", "0000000101-26-000001").put("sound_balance", true)
                .put("shares", "100").put("value", "2000");
        var liquid = new JSONObject(book.toString()).put("net_cash_floor", "1100");
        var detail = new JSONObject();
        var result = UsIndependentValuation.Stage.adjustedBookValue(book, liquid, null,
                BigDecimal.TEN, day, null, true, false, true, detail);
        assertEquals("cash_backed_half_book", result.route());
        var checks = detail.getJSONObject("adjusted_book_checks");
        assertTrue(checks.getBoolean("risk"));
        assertTrue(checks.getJSONObject("scenarios").getJSONObject("0.50").getBoolean("covers_market_cap"));
        assertFalse(checks.getJSONObject("scenarios").getJSONObject("0.33").getBoolean("covers_market_cap"));
        assertNull(UsIndependentValuation.Stage.adjustedBookValue(book, null, null,
                BigDecimal.TEN, day, null, true, false, false, new JSONObject()));
        var burn = new JSONObject().put("end", "2025-12-31").put("filed", "2026-03-01").put("fcf", "-101");
        assertNull(UsIndependentValuation.Stage.adjustedBookValue(book, liquid, burn,
                BigDecimal.TEN, day, null, true, false, false, new JSONObject()));
        assertNull(UsIndependentValuation.Stage.adjustedBookValue(book, liquid, null,
                BigDecimal.TEN, day, day.minusDays(2), true, false, false, new JSONObject()));
    }

    @Test public void independentBookDiscountRequiresCurrentAssetEvidenceButNoCashBalance() throws Exception {
        var day = LocalDate.parse("2026-12-14");
        var book = new JSONObject().put("end", "2026-09-30").put("filed", "2026-11-01")
                .put("accession", "0000000101-26-000001").put("shares", "100").put("value", "2200")
                .put("current_assets_after_liabilities", "1100");
        var row = new JSONObject().put("shares", "100");
        var result = UsIndependentValuation.Stage.independentBookDiscount(row, book, null, BigDecimal.TEN,
                day, null, true, false, true, new JSONObject());
        assertEquals("current_asset_backed_book_discount", result.route());
        book.remove("current_assets_after_liabilities");
        assertNull(UsIndependentValuation.Stage.independentBookDiscount(row, book, null, BigDecimal.TEN,
                day, null, true, false, true, new JSONObject()));
    }

    @Test public void highGrowthNeedsPremiumAfterGrowthAndWorseningMargins() throws Exception {
        var day = LocalDate.parse("2026-12-14");
        var sales = new JSONObject().put("filed", "2026-03-01").put("accession", "0000000101-26-000001")
                .put("start", "2025-01-01").put("end", "2025-12-31").put("prior_start", "2024-01-01")
                .put("prior_end", "2024-12-31").put("shares", "100").put("value", "150").put("prior", "100")
                .put("profit", "-30").put("prior_profit", "-15");
        var cash = new JSONObject(sales.toString()).put("value", "-30").put("prior", "-15")
                .put("fcf", "-40").put("prior_fcf", "-20");
        var result = UsIndependentValuation.Stage.annualOperatingValue(new JSONObject(), sales, cash,
                BigDecimal.valueOf(12), day, null, true, true, true, true, new JSONObject());
        assertEquals("growth_adjusted_annual_premium", result.route());
        assertNull(UsIndependentValuation.Stage.annualOperatingValue(new JSONObject(), sales, cash,
                BigDecimal.TEN, day, null, true, true, true, true, new JSONObject()));
        cash.put("fcf", "-15");
        assertNull(UsIndependentValuation.Stage.annualOperatingValue(new JSONObject(), sales, cash,
                BigDecimal.valueOf(12), day, null, true, true, true, true, new JSONObject()));
    }

    @Test public void aggregateSalesCanUseVerifiedPostSplitShareCount() throws Exception {
        var day = LocalDate.parse("2026-12-14");
        var split = LocalDate.parse("2026-06-01");
        var sales = new JSONObject().put("filed", "2026-03-01").put("accession", "0000000101-26-000001")
                .put("start", "2025-01-01").put("end", "2025-12-31").put("prior_start", "2024-01-01")
                .put("prior_end", "2024-12-31").put("shares", "1000").put("value", "100").put("prior", "100");
        var row = new JSONObject().put("shares", "100").put("share_date", "2026-09-30").put("filed", "2026-11-01");
        var facts = new JSONObject().put("sales", sales);
        var decision = UsIndependentValuation.Stage.measuredValueFallback(row, facts, BigDecimal.TEN, day,
                split, java.util.Set.of(), java.util.Set.of(), true, new JSONObject());
        assertEquals("extreme_sales_premium_after_growth", decision.route());
        assertFalse(decision.cheap());
        row.put("share_date", "2026-05-01");
        assertNull(UsIndependentValuation.Stage.measuredValueFallback(row, facts, BigDecimal.TEN, day,
                split, java.util.Set.of(), java.util.Set.of(), true, new JSONObject()));
    }

    private static JSONObject issuer(String symbol, int cik) throws Exception {
        var facts = new JSONObject();
        for (String name : java.util.List.of("book", "sales", "cash_flow")) {
            facts.put(name, new JSONObject().put("end", "2026-09-30").put("filed", "2026-11-01")
                    .put("shares", "100").put("value", name.equals("cash_flow") ? "100" : "1000"));
        }
        facts.getJSONObject("sales").put("profit", "100").put("prior", "975");
        return new JSONObject().put("symbol", symbol).put("cik", cik).put("sec_sic", "3571")
                .put("independent_facts", facts);
    }

    private static JSONObject units(String unit, JSONObject... rows) throws Exception {
        return new JSONObject().put("units", new JSONObject().put(unit, new JSONArray(java.util.List.of(rows))));
    }
}
