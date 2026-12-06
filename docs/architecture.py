"""Draws docs/architecture.png, the architecture diagram in the README.

Regenerate after changing it (needs matplotlib, e.g. in a virtualenv):
    python3 docs/architecture.py
"""

from pathlib import Path

import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt
from matplotlib.patches import FancyBboxPatch

OUT = Path(__file__).with_name("architecture.png")

WRITE = "#2563eb"  # blue: writes into MySQL
CDC = "#ea580c"    # orange: change capture and indexing
READ = "#16a34a"   # green: reads
INK = "#1f2937"
MUTED = "#6b7280"

fig, ax = plt.subplots(figsize=(22, 11.5), dpi=110)
ax.set_xlim(0, 22)
ax.set_ylim(-0.6, 11)
ax.axis("off")
fig.patch.set_facecolor("white")


def box(x0, y0, x1, y1, title, tech, lines=(), color=INK, fill="#f9fafb"):
    ax.add_patch(
        FancyBboxPatch(
            (x0, y0), x1 - x0, y1 - y0,
            boxstyle="round,pad=0.02,rounding_size=0.25",
            linewidth=2.2, edgecolor=color, facecolor=fill,
        )
    )
    cx = (x0 + x1) / 2
    ax.text(cx, y1 - 0.42, title, ha="center", va="center", fontsize=15, fontweight="bold", color=INK)
    ax.text(cx, y1 - 0.85, tech, ha="center", va="center", fontsize=11, color=MUTED, style="italic")
    for i, line in enumerate(lines):
        ax.text(x0 + 0.25, y1 - 1.38 - i * 0.42, line, ha="left", va="center", fontsize=10.5, color=INK)


def arrow(points, color, label=None, label_at=None, dashed=False, both=False, label_ha="center"):
    """A polyline through `points` with an arrowhead on the last segment."""
    style = (0, (5, 4)) if dashed else "solid"
    xs, ys = zip(*points)
    if len(points) > 2:
        ax.plot(xs[:-1], ys[:-1], color=color, linewidth=2.4, linestyle=style, solid_capstyle="butt")
    ax.annotate(
        "", xy=points[-1], xytext=points[-2],
        arrowprops=dict(
            arrowstyle="<|-|>" if both else "-|>", color=color, linewidth=2.4,
            linestyle=style, mutation_scale=22, shrinkA=0, shrinkB=0,
        ),
    )
    if label:
        lx, ly = label_at
        ax.text(lx, ly, label, ha=label_ha, va="center", fontsize=10.5, color=color, fontweight="bold",
                bbox=dict(boxstyle="round,pad=0.2", facecolor="white", edgecolor="none"))


def badge(x, y, n, color):
    ax.add_patch(plt.Circle((x, y), 0.27, color=color, zorder=5))
    ax.text(x, y, str(n), ha="center", va="center", fontsize=12, fontweight="bold", color="white", zorder=6)


# ------------------------------------------------------------------ boxes --

ax.text(0.4, 10.6, "business-search: architecture", fontsize=21, fontweight="bold", color=INK, va="center")
ax.text(0.4, 10.1, "MySQL is the source of truth; OpenSearch is a read model kept in sync by change data capture.",
        fontsize=12.5, color=MUTED, va="center")

box(0.4, 7.0, 3.4, 9.4, "Clients", "apps, curl, make", ["write businesses / reviews", "search, read details"])

box(0.4, 3.4, 3.4, 5.8, "Overture importer", "Spark batch · importer/",
    ["one area (default Berlin)", "maps places to API items", "ids ovt-<overture id>"], color=WRITE)

box(0.4, 0.4, 3.4, 2.4, "Overture Places", "public S3 · GeoParquet", ["monthly releases"], color=MUTED, fill="#ffffff")

box(4.6, 3.4, 9.0, 9.4, "business-search API", "Scala 3 · http4s · :8090",
    ["PUT  /v1/businesses/{id}",
     "POST /v1/businesses/batch",
     "PUT|DELETE /v1/businesses/{id}/review",
     "",
     "GET  /v1/businesses/{id}",
     "GET  /v1/businesses/{id}/reviews",
     "",
     "GET  /v1/search",
     "  text × rating × distance"])

box(10.0, 7.0, 13.4, 9.4, "MySQL 8.4", "source of truth · doobie",
    ["tables: business, review", "rating recalculated per", "review write (same txn)"], color=WRITE)

box(14.6, 7.0, 17.6, 9.4, "Debezium", "Kafka Connect · CDC",
    ["reads the binlog", "(ROW format, GTID)", "one event per row change"], color=CDC)

box(18.6, 7.0, 21.6, 9.4, "Redpanda", "Kafka API",
    ["yelp.yelp.business", "yelp.yelp.review", "keyed by business_id"], color=CDC)

box(18.6, 3.4, 21.6, 5.8, "Indexer", "Spark Structured Streaming",
    ["latest event per business", "adds review_text", "_bulk, checkpointed"], color=CDC)

box(14.6, 0.4, 17.6, 3.0, "OpenSearch", "index: businesses",
    ["full text + geo_point", "rebuildable read model"], color=READ)

# ----------------------------------------------------------------- arrows --

# Write path
arrow([(3.4, 8.7), (4.6, 8.7)], WRITE)
arrow([(4.6, 7.7), (3.4, 7.7)], READ)
arrow([(1.9, 2.4), (1.9, 3.4)], MUTED, "read bbox", (2.55, 2.9))
arrow([(3.4, 4.6), (4.6, 4.6)], WRITE)
ax.text(4.0, 5.05, "batch\nPOST", ha="center", va="center", fontsize=10, color=WRITE, fontweight="bold")
arrow([(9.0, 8.7), (10.0, 8.7)], WRITE, "upsert", (9.5, 9.05))
arrow([(10.0, 7.6), (9.0, 7.6)], READ, "details", (9.5, 7.25))

# CDC and indexing
arrow([(13.4, 8.2), (14.6, 8.2)], CDC, "binlog", (14.0, 8.6))
arrow([(17.6, 8.2), (18.6, 8.2)], CDC, "events", (18.1, 8.6))
arrow([(20.1, 7.0), (20.1, 5.8)], CDC, "every 2 s", (20.95, 6.4))
arrow([(20.1, 3.4), (20.1, 1.7), (17.6, 1.7)], CDC, "_bulk index / delete", (19.1, 2.05))
arrow([(18.6, 4.6), (11.7, 4.6), (11.7, 7.0)], CDC, "reads review text (newest 100)", (14.6, 4.95), dashed=True)

# Read path: search
arrow([(6.6, 3.4), (6.6, 1.7), (14.6, 1.7)], READ, "search query (function_score)", (10.6, 2.05))

# Step numbers, explained in the README
badge(3.95, 9.05, 1, WRITE)
badge(9.5, 9.6, 2, WRITE)
badge(14.0, 9.0, 3, CDC)
badge(19.55, 6.4, 4, CDC)
badge(19.1, 1.25, 5, CDC)
badge(10.6, 1.25, 6, READ)

# ----------------------------------------------------------------- legend --

for i, (color, text) in enumerate([
    (WRITE, "write path: into MySQL"),
    (CDC, "change capture and indexing (seconds behind MySQL)"),
    (READ, "read path: search from OpenSearch, details from MySQL"),
]):
    y = -0.25
    x = [0.4, 5.6, 13.0][i]
    ax.plot([x, x + 0.7], [y, y], color=color, linewidth=3)
    ax.text(x + 0.85, y, text, va="center", fontsize=11, color=INK)

fig.savefig(OUT, bbox_inches="tight", pad_inches=0.3, facecolor="white")
print(f"wrote {OUT}")
