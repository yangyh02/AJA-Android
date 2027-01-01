"""Preserve the list as a rigid block on a tall display, including the card grid."""
import cv2
import numpy as np

from merlin.screen import HEIGHT, WIDTH
from merlin.search import peak
from merlin.warehouse_layout import BOXES, layout
if __package__:
    from .phone_layout import RegisteredView
else:
    from phone_layout import RegisteredView


def hall_view(frame):
    """Recheck on every frame. The anchors move when the panel expands."""
    h, w = frame.shape[:2]
    height = round(h * WIDTH / w)
    extra = height - HEIGHT
    if extra < 12:
        return None
    # Only a narrow strip is needed. Keep the native 720-wide capture cheap.
    width = 165
    strip = frame[:, :round(width * w / WIDTH)]
    if (strip.shape[1], h) != (width, height):
        strip = cv2.resize(strip, (width, height), interpolation=cv2.INTER_AREA)
    first, second = "共鸣之手", "共鸣骑士"
    x0, y0, _, _ = BOXES[first]
    gap = BOXES[second][1] - y0
    templates = layout()
    # Locate in gray, confirm in color. Neither a seasonal button nor a generic back arrow is
    # sufficient to shift this viewport. Reject dimmed panels behind modals.
    gray = cv2.cvtColor(strip, cv2.COLOR_BGR2GRAY)
    marker = cv2.cvtColor(templates[first], cv2.COLOR_BGR2GRAY)
    score, a = peak(gray, marker, (15, y0-10, 135, 400 + extra))
    if not a or score < .88 or peak(strip, templates[first], a)[0] < .89:
        return None
    x, y, _, _ = a
    tw, th = BOXES[second][2:]
    score, b = peak(strip, templates[second], (x-4, y+gap-4, tw+8, th+8))
    if (not b or score < .89 or abs(b[0]-x) > 3 or abs(b[1]-y-gap) > 3):
        return None
    for (left, top, tw, th), name in ((a, first), (b, second)):
        if cv2.absdiff(strip[top:top+th, left:left+tw], templates[name]).mean() > 28:
            return None

    # At reference width the first header is at 214 when fully expanded
    # and 560 on entry. Unknown mid-animation positions must not trigger a
    # change. Edge-pinned, centered and notch-shifted layouts are all valid.
    open_y = y0
    entry_y = 560
    if y <= open_y + extra and y < entry_y:
        dy = y - open_y
    elif y >= entry_y and y > open_y + extra:
        dy = y - entry_y
    else:
        return None
    if not -6 <= dy <= extra + 6:
        return None
    # WarehouseScanner reads rows 244..1033, then the UI footer starts
    # at 1093. Compress the extra space only in this control-free gap.
    rows = np.arange(HEIGHT, dtype=np.float32)
    rows += np.interp(rows, (1040, 1080), (dy, extra)).astype(np.float32)
    cols = np.arange(WIDTH, dtype=np.float32) + x - x0
    return RegisteredView(w, h, (cols+.5)*(w/WIDTH)-.5, (rows+.5)*(h/height)-.5)
