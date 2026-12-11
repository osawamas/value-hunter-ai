package jp.valuehunter.privatewatch;
import org.json.*;
import org.junit.Test;
import java.time.LocalDate;
import static org.junit.Assert.*;
public class UsDisclosureEvidenceTest {
 @Test public void foreignActivityDiscoveryDoesNotRequireDomesticItemCodes() throws Exception {
   var day=LocalDate.parse("2026-11-26");
   var recent=new JSONObject().put("form",new JSONArray().put("6-K").put("6-K").put("6-K"))
       .put("filingDate",new JSONArray().put("2026-11-25").put("2026-11-26").put("2026-09-01"))
       .put("items",new JSONArray().put("").put("").put(""))
       .put("accessionNumber",new JSONArray().put("0000001234-26-000001").put("0000001234-26-000002").put("0000001234-26-000003"))
       .put("primaryDocument",new JSONArray().put("report.htm").put("future.htm").put("old.htm"));
   var payload=new JSONObject().put("cik","0000001234").put("filings",new JSONObject().put("recent",recent));
   var originals=UsDisclosureEvidence.recentActivity(payload,1234,day);
   assertEquals(1, originals.size());
   assertTrue(originals.get(0).url().endsWith("/report.htm"));
   assertTrue(UsDisclosureEvidence.recentActivity(payload,999,day).isEmpty());
 }
 @Test public void insiderPurchaseRequiresDirectPaidOrdinarySharesAndMatchingIssuer() throws Exception {
   var filed=LocalDate.parse("2026-11-25");
   var original=new UsDisclosureEvidence.Original(filed,1234,"0000001234-26-000001","https://www.sec.gov/Archives/edgar/data/1234/000000123426000001/form4.xml");
   String xml="<ownershipDocument><documentType>4</documentType><aff10b5One>0</aff10b5One>"
      +"<issuer><issuerCik>0000001234</issuerCik></issuer><reportingOwner><reportingOwnerRelationship><isOfficer>1</isOfficer></reportingOwnerRelationship></reportingOwner>"
      +"<nonDerivativeTable><nonDerivativeTransaction><securityTitle><value>Common Stock</value></securityTitle>"
      +"<transactionDate><value>2026-11-24</value></transactionDate>"
      +"<transactionCoding><transactionCode>P</transactionCode><equitySwapInvolved>0</equitySwapInvolved></transactionCoding>"
      +"<transactionAmounts><transactionShares><value>100</value></transactionShares><transactionPricePerShare><value>12.50</value></transactionPricePerShare>"
      +"<transactionAcquiredDisposedCode><value>A</value></transactionAcquiredDisposedCode></transactionAmounts>"
      +"<ownershipNature><directOrIndirectOwnership><value>D</value></directOrIndirectOwnership></ownershipNature>"
      +"</nonDerivativeTransaction></nonDerivativeTable></ownershipDocument>";
   var evidence=UsDisclosureEvidence.confirmedInsiderPurchase(original,xml);
   assertNotNull(evidence);
   assertEquals("insider_purchase", evidence.getString("kind"));
   assertEquals("1250.00",evidence.getString("reported_purchase_amount"));
   assertNull(UsDisclosureEvidence.confirmedInsiderPurchase(original,xml.replace("0000001234","0000009999")));
   assertNull(UsDisclosureEvidence.confirmedInsiderPurchase(original,xml.replace(">P<",">A<")));
   assertNull(UsDisclosureEvidence.confirmedInsiderPurchase(original,xml.replace("<aff10b5One>0","<aff10b5One>1")));
   assertNull(UsDisclosureEvidence.confirmedInsiderPurchase(original,xml.replace("2026-11-24","2026-11-26")));
   assertNull(UsDisclosureEvidence.confirmedInsiderPurchase(original,"<!DOCTYPE ownershipDocument SYSTEM 'https://example.invalid/test'>"+xml));
   var row=new JSONObject().put("cik",1234);
   UsDisclosureEvidence.recordActivity(row,evidence);
   assertEquals(3,UsDisclosureEvidence.activity(row,filed.plusDays(1)).strength());
   assertEquals(0,UsDisclosureEvidence.activity(row,filed).strength());
 }
 @Test public void fixedContractValueRequiresAnExplicitCurrencyAndRejectsEstimates() {
   assertEquals("12500000", UsDisclosureEvidence.disclosedContractValue(
           "the total contract value is usd 12.5 million").toPlainString());
   assertNull(UsDisclosureEvidence.disclosedContractValue("the estimated total contract value is usd 12.5 million"));
   assertNull(UsDisclosureEvidence.disclosedContractValue("the total contract value is $12.5 million"));
 }

 @Test public void commercialAgreementRequiresOriginalTermsAndRejectsNonBindingAnnouncements() throws Exception {
   var filed = LocalDate.parse("2026-11-25");
   var original = new UsDisclosureEvidence.Original(filed, 1234, "0000001234-26-000001",
           "https://www.sec.gov/Archives/edgar/data/1234/000000123426000001/report.htm");
   assertNull(UsDisclosureEvidence.confirmedCommercialAgreement(original,
           "<h2>Item 1.01</h2> The company signed a non-binding letter of intent for a supply agreement with a customer."));
   assertNull(UsDisclosureEvidence.confirmedCommercialAgreement(original,
           "<h2>Item 1.01</h2> The company signed a securities purchase agreement with a customer."));
   var verified = UsDisclosureEvidence.confirmedCommercialAgreement(original,
           "<h2>Item 1.01</h2> The company entered into a supply agreement with a customer.");
   assertNotNull(verified);
   var row = new JSONObject().put("cik", 1234).put("verified_disclosure", verified);
   assertTrue(UsDisclosureEvidence.hasCommercialAgreement(row, filed.plusDays(1)));
   assertFalse(UsDisclosureEvidence.hasCommercialAgreement(row, filed));
 }

 @Test public void commercialTerminationBlocksMarketActivityWithoutChangingFinancialScore() throws Exception {
   var day = LocalDate.parse("2026-11-26");
   var event = new JSONObject().put("day", day.minusDays(1).toString()).put("cik", 1234)
           .put("items", new JSONArray().put("1.02"));
   var row = new JSONObject().put("cik", 1234).put("disclosure_events", new JSONArray().put(event));
   var score = new ValueAlertMeter.Score(70, 1, 3);
   assertTrue(UsDisclosureEvidence.marketAdverse(row, day));
   assertEquals(score, UsDisclosureEvidence.adjust(score, row, day));
 }

 @Test public void asOfIdentityAndNoContractBonus() throws Exception {
   var day=LocalDate.parse("2026-11-26");
   var recent=new JSONObject().put("form",new JSONArray().put("8-K").put("8-K").put("8-K"))
    .put("filingDate",new JSONArray().put("2026-11-25").put("2026-11-25").put("2026-11-26"))
    .put("items",new JSONArray().put("1.01").put("2.06,4.02").put("1.03"))
    .put("accessionNumber",new JSONArray().put("0000001234-26-000001").put("0000001234-26-000002").put("0000001234-26-000003"));
   var payload=new JSONObject().put("cik","0000001234").put("sic","3571").put("filings",new JSONObject().put("recent",recent));
   assertEquals("3571", UsDisclosureEvidence.industryCode(payload, 1234));
   var events=UsDisclosureEvidence.read(payload,1234,day);
   assertEquals(1,events.length());
   assertEquals(0,UsDisclosureEvidence.read(payload,999,day).length());
   var row=new JSONObject().put("cik",1234).put("disclosure_events",events);
   var score=new ValueAlertMeter.Score(85,3,4);
   assertEquals(75,UsDisclosureEvidence.adjust(score,row,day).points());
   assertEquals(85,UsDisclosureEvidence.adjust(score,row,day.minusDays(1)).points());
 }
}
