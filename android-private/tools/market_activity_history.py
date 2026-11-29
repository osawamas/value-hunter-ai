"""Price path evidence from ordered, same-share-basis closes."""
from decimal import Decimal


def dimensions(closes, recent_count):
    if len(closes) <= recent_count or any(close <= 0 for close in closes):
        return None
    low, high = min(closes), max(closes)
    if high <= low:
        return None
    latest = closes[-1]
    return (latest / closes[0], (latest - low) / (high - low),
            latest / high, latest / min(closes[-recent_count:]))


def recovery(values):
    return (values is not None and values[1] <= Decimal("0.45")
            and values[2] >= Decimal("0.55") and values[3] >= Decimal("1.05"))


def worst_drawdown(closes):
    peak = closes[0]
    worst = Decimal(1)
    for close in closes[1:]:
        peak = max(peak, close)
        worst = min(worst, close / peak)
    return worst


def resilient(values, drawdown):
    return (values is not None and values[1] <= Decimal("0.55")
            and values[2] >= Decimal("0.70") and values[3] >= Decimal("1.025")
            and drawdown >= Decimal("0.55"))


def encode(values):
    return [format(value, ".8g") for value in values]
