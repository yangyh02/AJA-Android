"""Read only the ticket balance at the upper right of the hunt board."""


def _two_ones(ink):
    """Disambiguate two thin ones before OCR can merge them into a single 1."""
    import numpy as np

    # Look for two independent upright strokes with a serif at each end.
    # Only inspect the balance, never a timer or the capacity in the footer.
    rows = np.flatnonzero(ink.sum(axis=1) >= 4)
    if not rows.size:
        return False
    top, end = int(rows[0]), int(rows[-1])+1
    if not 15 <= end-top <= 21:
        return False
    text = ink[top:end]
    middle = text[4:-3]
    middle = middle & (middle.sum(axis=0) >= 3)
    stems = np.flatnonzero(middle.mean(axis=0) >= .85)
    groups = np.split(stems, np.flatnonzero(np.diff(stems) > 1)+1)
    if len(groups) != 2 or any(not 2 <= len(g) <= 5 for g in groups):
        return False
    left, right = (g.mean() for g in groups)
    if not (8 <= right-left <= 15 and abs((right+left)/2-ink.shape[1]/2) <= 3):
        return False
    if (middle.sum(axis=1) > len(stems)+2).sum() > 1:
        return False
    split = round((left+right)/2)
    for digit in (text[:, :split], text[:, split:]):
        width = (digit.any(axis=0)).sum()
        if not 5 <= width <= 10:
            return False
        if digit[:4].sum(axis=1).max() < 4 or digit[-3:].sum(axis=1).max() < 5:
            return False
        if not digit[4:-3].any(axis=1).all():
            return False
    return True


def read_search(reader, frame):
    import re
    import numpy as np
    from recognition import crop, match_template

    # Locate the balance from the ticket, without touching the footer.
    box = (600, 11, 43, 28)
    if reader.counter_icon is not None:
        score, icon = match_template(frame, reader.counter_icon, (365, 0, 250, 156))
        if not icon or score < .80:
            return None, box, 0., "右上角搜寻券图标未定位"
        box = (icon[0]+81, icon[1], 43, 28)
    x, y, w, h = box
    # Ignore the curved edges of the counter and find the actual text span.
    # A wide OCR input can return blank on thin numbers such as 17.
    patch = crop(frame, box)
    ink = patch[2:-2, 6:-6].min(axis=2) > 165
    columns = np.flatnonzero(ink.sum(axis=0) >= 3)
    if not columns.size or ink.any(axis=1).sum() < 10:
        return None, box, 0., "右上角搜寻次数被遮挡或未显示"
    left, right = int(columns[0])+6, int(columns[-1])+7
    width = right-left
    if 12 <= width <= 25 and _two_ones(ink):
        return 11, box, 1., ""
    # A gap between two substantial strokes rules out a single 1, even if
    # the combined span is narrower than the normal two-digit cut-off.
    separated = width >= 12 and (np.diff(columns) >= 4).any()
    # Separate calls keep the OCR adapter from padding narrow crops back
    # to the full width. Identical inputs use the bounded phone OCR cache.
    areas = [(6, 2, w-6, h-2), (left-4, 1, right+4, h-1),
             (left-5, 1, right+5, h-1), (0, 0, w, h),
             (left-2, 1, right+2, h-1), (3, 0, w-2, h)]
    if width <= 14:
        areas[1:1] = [(4, 2, w-4, h-2), (5, 2, w-5, h-2), (9, 1, w-9, h-1)]

    def variants():
        for a, b, c, d in dict.fromkeys(areas):
            yield patch[b:d, a:c]
        # A narrow anti-aliased single digit can be lost against the bar.
        tight = patch[1:-1, left-4:right+4]
        yield 255-tight
        mono = np.clip((tight.min(axis=2).astype(np.int16)-100)*2, 0, 255).astype(np.uint8)
        enhanced = np.repeat(mono[:, :, None], 3, axis=2)
        yield enhanced
        yield 255-enhanced

    votes = {}
    digits = str.maketrans("０１２３４５６７８９", "0123456789")
    for image in variants():
        text, score = reader.ocr([image])[0][0]
        text = text.strip().translate(digits)
        if not re.fullmatch(r"0|[1-9][0-9]?", text):
            continue
        # Reject missing leading digits and hallucinated tens.
        if (len(text) == 1 and (width >= 16 or separated)) or (len(text) == 2 and width <= 13):
            continue
        # The recognizer includes one blank in its denominator.
        quality = min(1., score*(len(text)+1)/len(text))
        if quality < .60:
            continue
        readings = votes.setdefault(text, [])
        readings.append(quality)
        if len(votes) == 1 and len(readings) >= 2 and max(readings) >= .85:
            return int(text), box, max(readings), ""
    reason = "右上角搜寻次数读数冲突" if len(votes) > 1 else "右上角搜寻次数未读清"
    reason += f"（字宽 {width}，候选 {','.join(votes) or '无'}）"
    return None, box, 0., reason
