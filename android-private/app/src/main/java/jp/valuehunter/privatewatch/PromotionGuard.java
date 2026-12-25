package jp.valuehunter.privatewatch;

/** Integration contract, not a valuation engine. No symbol allowlist. */
final class PromotionGuard {
 enum Decision { PRESERVE, HOLD, SHADOW, FORMAL_CHEAP, FORMAL_NONCHEAP }
 enum Direction { CHEAP, NONCHEAP, UNKNOWN }
 record Evidence(Direction direction, boolean identityVerified, boolean priceBasisVerified,
 boolean routeFactsVerified, boolean valuationConflictResolved, boolean risk, boolean productionEnabled) {}
 static Decision decide(boolean alreadyFormal, Evidence e) {
  if (alreadyFormal) return Decision.PRESERVE;
  if (e == null || e.direction()==null || e.direction()==Direction.UNKNOWN) return Decision.HOLD;
  if (!e.identityVerified() || !e.priceBasisVerified() || !e.routeFactsVerified() || !e.valuationConflictResolved()) return Decision.HOLD;
  if (!e.productionEnabled()) return Decision.SHADOW;
  return e.direction()==Direction.CHEAP ? Decision.FORMAL_CHEAP : Decision.FORMAL_NONCHEAP;
 }
}
