import { useEffect, useId, useRef, useState, type PointerEvent } from "react";

import { formatMinorUnits } from "../../api/format";
import { amountTicks, barPath, dayTicks } from "./chartScale";
import { dayNumber, isoDay, type CurrencyCode, type DailySummaryRow, type DayRange } from "./dailySummary";

const HEIGHT = 220;
const MARGIN = { top: 10, right: 12, bottom: 28 };
const MAX_BAR_WIDTH = 24;
/** The band behind the day under the pointer: visible for a thin bar, not a wall for a single day. */
const MIN_BAND_WIDTH = 2;
const MAX_BAND_WIDTH = 40;
/** Used until the first measurement, and where the browser cannot measure. */
const DEFAULT_WIDTH = 640;
/** Widest average character of the 12 px axis labels ("-JP¥20K"), rounded up. */
const LABEL_CHARACTER_WIDTH = 8;
/** Half the width of the longest date label. A label closer to the edge would be cut off. */
const HALF_DATE_LABEL = 32;
const AXIS_TEXT = "fill-slate-600 text-xs tabular-nums dark:fill-slate-400";

export function countLabel(count: number, singular: string): string {
  return `${count.toLocaleString("en-CA")} ${singular}${count === 1 ? "" : "s"}`;
}

/** The chart is drawn at its real width, so its labels keep their size on a phone. */
function useWidth() {
  const ref = useRef<HTMLDivElement>(null);
  const [width, setWidth] = useState(DEFAULT_WIDTH);
  useEffect(() => {
    if (ref.current === null || typeof ResizeObserver === "undefined") {
      return;
    }
    const observer = new ResizeObserver(([entry]) => {
      if (entry !== undefined && entry.contentRect.width > 0) {
        setWidth(Math.floor(entry.contentRect.width));
      }
    });
    observer.observe(ref.current);
    return () => observer.disconnect();
  }, []);
  return { ref, width };
}

function description(rows: readonly DailySummaryRow[], range: DayRange, currency: CurrencyCode): string {
  const [first, ...rest] = rows;
  if (first === undefined) {
    return "No payments or refunds.";
  }
  const amount = (row: DailySummaryRow): string => `${formatMinorUnits(row.net_minor, currency)} on ${row.date}`;
  if (range.from === range.to) {
    return `Net on ${range.from}: ${formatMinorUnits(first.net_minor, currency)}.`;
  }
  const period = `per UTC day from ${range.from} to ${range.to}`;
  if (rest.length === 0) {
    return `Net ${period}. The only day with payments or refunds: ${amount(first)}.`;
  }
  const highest = rest.reduce((best, row) => (row.net_minor > best.net_minor ? row : best), first);
  const lowest = rest.reduce((worst, row) => (row.net_minor < worst.net_minor ? row : worst), first);
  return `Net ${period}. Highest: ${amount(highest)}. Lowest: ${amount(lowest)}.`;
}

/**
 * Net per day as bars around a zero line. The time axis covers every day of the range, so a day
 * the API left out shows as a gap. For assistive technology the chart is one image with a name and
 * a short description; the table below it holds every value.
 */
export function DailyNetChart({
  currency,
  rows,
  range,
}: {
  currency: CurrencyCode;
  rows: readonly DailySummaryRow[];
  range: DayRange;
}) {
  const { ref, width } = useWidth();
  const descriptionId = useId();
  const [pointedDay, setPointedDay] = useState<number | null>(null);

  const firstDay = dayNumber(range.from);
  const lastDay = dayNumber(range.to);
  const days = lastDay - firstDay + 1;

  const yTicks = amountTicks(
    rows.map((row) => row.net_minor),
    currency,
  );
  const low = yTicks[0]?.value ?? 0;
  const high = yTicks.at(-1)?.value ?? 1;
  const left = Math.max(...yTicks.map((tick) => tick.label.length)) * LABEL_CHARACTER_WIDTH + 8;
  const plotWidth = Math.max(1, width - left - MARGIN.right);
  const plotBottom = HEIGHT - MARGIN.bottom;
  const y = (amount: number): number => MARGIN.top + ((high - amount) / (high - low)) * (plotBottom - MARGIN.top);

  const slot = plotWidth / days;
  const barWidth = Math.min(MAX_BAR_WIDTH, Math.max(1, slot - Math.min(2, slot / 4)));
  const bandWidth = Math.min(MAX_BAND_WIDTH, Math.max(MIN_BAND_WIDTH, slot));
  const center = (day: number): number => left + (day - firstDay + 0.5) * slot;

  function pointAt(event: PointerEvent<SVGSVGElement>): void {
    const x = event.clientX - event.currentTarget.getBoundingClientRect().left - left;
    const index = Math.floor(x / slot);
    setPointedDay(firstDay + Math.min(days - 1, Math.max(0, index)));
  }

  // The range can change while a day is pointed at.
  const day = pointedDay !== null && pointedDay >= firstDay && pointedDay <= lastDay ? pointedDay : null;
  const pointedDate = day === null ? null : isoDay(day);
  const pointedRow = rows.find((row) => row.date === pointedDate);

  return (
    <div>
      <p id={descriptionId} className="text-sm text-slate-600 dark:text-slate-400">
        {description(rows, range, currency)}
      </p>
      {/* A pointer-only extra: the table has the same values for everyone else. */}
      <p aria-hidden="true" className="mt-2 min-h-10 text-sm sm:min-h-5">
        {pointedDate === null ? (
          <span className="text-slate-500 dark:text-slate-400">Point at a day to see its values.</span>
        ) : pointedRow === undefined ? (
          `${pointedDate} · No payments or refunds`
        ) : (
          <>
            {pointedDate} · Net{" "}
            <strong className="font-semibold">{formatMinorUnits(pointedRow.net_minor, currency)}</strong> ·{" "}
            {countLabel(pointedRow.payments_count, "payment")} · {countLabel(pointedRow.refunds_count, "refund")}
          </>
        )}
      </p>
      <div ref={ref} className="mt-1 w-full overflow-hidden">
        <svg
          role="img"
          aria-label={`Net per day in ${currency}`}
          aria-describedby={descriptionId}
          width={width}
          height={HEIGHT}
          className="block touch-pan-y"
          onPointerDown={pointAt}
          onPointerMove={pointAt}
          onPointerLeave={(event) => {
            // Lifting a finger also "leaves"; the values should stay readable after a tap.
            if (event.pointerType !== "touch") {
              setPointedDay(null);
            }
          }}
        >
          {day !== null && (
            <rect
              x={center(day) - bandWidth / 2}
              y={MARGIN.top}
              width={bandWidth}
              height={plotBottom - MARGIN.top}
              className="fill-slate-200 dark:fill-slate-700"
            />
          )}
          {yTicks.map((tick) => (
            <g key={tick.value}>
              <line
                x1={left}
                x2={width - MARGIN.right}
                y1={y(tick.value)}
                y2={y(tick.value)}
                className="stroke-slate-200 dark:stroke-slate-800"
              />
              <text x={left - 8} y={y(tick.value)} dy="0.32em" textAnchor="end" className={AXIS_TEXT}>
                {tick.label}
              </text>
            </g>
          ))}
          {rows
            .filter((row) => row.net_minor !== 0)
            .map((row) => (
              <path
                key={row.date}
                data-day={row.date}
                d={barPath(center(dayNumber(row.date)) - barWidth / 2, barWidth, y(0), y(row.net_minor))}
                className={row.net_minor < 0 ? "fill-orange-600" : "fill-sky-600"}
              />
            ))}
          <line
            data-zero-line=""
            x1={left}
            x2={width - MARGIN.right}
            y1={y(0)}
            y2={y(0)}
            className="stroke-slate-500 dark:stroke-slate-400"
          />
          {dayTicks(firstDay, lastDay, slot)
            .filter((tick) => center(tick.value) + HALF_DATE_LABEL <= width)
            .map((tick) => (
              <text
                key={tick.value}
                data-day-label=""
                x={center(tick.value)}
                y={HEIGHT - 8}
                textAnchor="middle"
                className={AXIS_TEXT}
              >
                {tick.label}
              </text>
            ))}
        </svg>
      </div>
    </div>
  );
}
