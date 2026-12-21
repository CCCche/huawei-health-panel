"""Panel's own RR-interval rhythm classifier for PPG measurements."""
import math


def _quantile(sorted_values, q):
    if not sorted_values:
        return 0.0
    pos = (len(sorted_values) - 1) * q
    low = int(math.floor(pos))
    high = min(len(sorted_values) - 1, low + 1)
    return sorted_values[low] + (sorted_values[high] - sorted_values[low]) * (pos - low)


def classify_rr(intervals):
    """Classify one measurement from raw RR intervals (ms).

    Returns (code, hr, detail) where code follows the shared panel categories:
    0 normal, 1 irregular rhythm, 4 suspected AF, 8 suspected premature beat.
    """
    # Physiological RR range: 240-2400 ms covers 25-250 bpm (adult resting reference 60-100 bpm).
    values = [float(v) for v in intervals
              if isinstance(v, (int, float)) and math.isfinite(v) and 240 <= v <= 2400]
    if len(values) < 8:
        return None, None, None
    sorted_rr = sorted(values)
    median_rr = _quantile(sorted_rr, 0.50)
    if median_rr <= 0:
        return None, None, None
    q10 = _quantile(sorted_rr, 0.10)
    q90 = _quantile(sorted_rr, 0.90)
    mean_rr = sum(values) / len(values)
    std_rr = math.sqrt(sum((value - mean_rr) ** 2 for value in values) / len(values))
    cv_rr = std_rr / mean_rr if mean_rr > 0 else 0.0
    iqr_ratio = (_quantile(sorted_rr, 0.75) - _quantile(sorted_rr, 0.25)) / median_rr
    diffs = [abs(values[index + 1] - values[index]) for index in range(len(values) - 1)]
    rmssd_ratio = (math.sqrt(sum(diff * diff for diff in diffs) / len(diffs)) / median_rr
                   if diffs else 0.0)
    irregular_step_ratio = (sum(1 for diff in diffs if diff / median_rr > 0.15) / len(diffs)
                            if diffs else 0.0)
    # Premature beat: coupling RR < 80% of the median (prematurity >= 20%), followed by a
    # pause above the median (covers atrial premature beats with incomplete compensation and
    # ventricular premature beats with full compensatory pause).
    premature_count = 0
    for index, value in enumerate(values):
        if value < 0.80 * median_rr and index + 1 < len(values) and values[index + 1] > 1.05 * median_rr:
            premature_count += 1

    # Suspected AF (PPG surrogate): irregularly irregular RR with >=40% adjacent changes >15%,
    # RR coefficient of variation >=12%, and increased RMSSD (>=15%) or IQR (>=10%).
    if (irregular_step_ratio >= 0.40 and cv_rr >= 0.12
            and (rmssd_ratio >= 0.15 or iqr_ratio >= 0.10)):
        code = 4
    elif premature_count >= 1 and irregular_step_ratio < 0.45:
        code = 8
    # Irregular rhythm (incl. marked sinus arrhythmia): robust RR variation clearly above
    # common respiratory variation — RR CV >= 15%, 10th-90th percentile span >= 200 ms and
    # >= 22% of median, or >= 25% adjacent RR steps > 15%.
    elif (cv_rr >= 0.15
          or ((q90 - q10) >= 200 and (q90 - q10) / median_rr >= 0.22)
          or irregular_step_ratio >= 0.25):
        code = 1
    else:
        code = 0

    classes = [0] * len(values)
    if code == 4:
        for index in range(len(values)):
            if abs(values[index] - median_rr) / median_rr > 0.15:
                classes[index] = 3
    elif code == 8:
        for index in range(len(values)):
            if values[index] < 0.80 * median_rr:
                classes[index] = 8
    elif code == 1:
        for index in range(len(values)):
            if abs(values[index] - median_rr) / median_rr > 0.18:
                classes[index] = 3
    hr = round(60000 / (sum(values) / len(values)), 1)
    detail = None
    if code != 0:
        detail = {
            "min": round(60000 / max(values)),
            "max": round(60000 / min(values)),
            "intervals": values,
            "classes": classes,
        }
    return code, hr, detail
