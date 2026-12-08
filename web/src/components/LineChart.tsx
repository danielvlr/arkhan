import { useMemo, useRef, useState, type MouseEvent } from "react";

export interface Series {
  name: string;
  color: string;
}

export interface Point {
  /** ISO date of the point (or of the start of its week / month). */
  date: string;
  /** One value per series; null draws a gap, it is never interpolated. */
  values: (number | null)[];
}

const W = 600;
const H = 230;
const M = { top: 10, right: 14, bottom: 24, left: 46 };

/** A round step (1, 2, 5 x 10^n) that gives about four intervals, so axis labels are round numbers. */
function niceStep(max: number): number {
  const rough = max / 4;
  const magnitude = Math.pow(10, Math.floor(Math.log10(rough)));
  const candidates = [1, 2, 5, 10].map((m) => m * magnitude);
  return candidates.find((step) => step >= rough) ?? 10 * magnitude;
}

/**
 * A small time-series line chart in plain SVG: one y-axis starting at zero, hairline grid,
 * 2px lines, gaps where data is missing, and a crosshair with a tooltip on hover.
 * Written by hand instead of pulling in a chart library, because this is the only chart.
 */
export function LineChart({
  points,
  series,
  unit,
  decimals = 2,
  fitToData = false,
  hoverIndex,
  onHover,
}: {
  points: Point[];
  series: Series[];
  unit: string;
  decimals?: number;
  /**
   * By default the y-axis starts at zero. For a quantity whose changes are small against its
   * size (fleet capacity moves by 2% around 100,000 MW) that draws a flat line, so such a chart
   * may ask for an axis fitted to the data instead; it is a line, not a bar, so no length is
   * being compared against a baseline.
   */
  fitToData?: boolean;
  /** When given, the hovered point is controlled from outside, so several charts can share one crosshair. */
  hoverIndex?: number | null;
  onHover?: (index: number | null) => void;
}) {
  const [ownHover, setOwnHover] = useState<number | null>(null);
  const controlled = onHover !== undefined;
  const hover = controlled ? (hoverIndex ?? null) : ownHover;
  const setHover = controlled ? onHover : setOwnHover;
  const svg = useRef<SVGSVGElement>(null);

  const { x, y, yTicks, paths, ticks } = useMemo(() => {
    const values = points.flatMap((p) => p.values.filter((v): v is number => v !== null));
    const max = Math.max(1, ...values);
    const min = fitToData && values.length > 0 ? Math.min(...values) : 0;
    const step = niceStep(Math.max(max - min, max * 0.01, 1e-9));
    const yMin = fitToData ? Math.floor(min / step) * step : 0;
    const yMax = Math.max(Math.ceil(max / step) * step, yMin + step);
    const innerW = W - M.left - M.right;
    const innerH = H - M.top - M.bottom;
    const x = (i: number) => M.left + (points.length <= 1 ? innerW / 2 : (i / (points.length - 1)) * innerW);
    const y = (v: number) => M.top + innerH - ((v - yMin) / (yMax - yMin)) * innerH;
    const paths = series.map((_, s) => {
      let d = "";
      let penDown = false;
      points.forEach((p, i) => {
        const v = p.values[s];
        if (v === null) {
          penDown = false; // lift the pen: a missing day is a visible break in the line
          return;
        }
        d += `${penDown ? "L" : "M"}${x(i).toFixed(1)},${y(v).toFixed(1)}`;
        penDown = true;
      });
      return d;
    });
    const tickCount = Math.min(6, points.length);
    const ticks = Array.from({ length: tickCount }, (_, k) =>
      tickCount === 1 ? 0 : Math.round((k / (tickCount - 1)) * (points.length - 1)),
    );
    const yTicks = Array.from({ length: Math.round((yMax - yMin) / step) + 1 }, (_, k) => Number((yMin + k * step).toFixed(6)));
    return { x, y, yTicks, paths, ticks };
  }, [points, series, fitToData]);

  function onMove(event: MouseEvent<SVGRectElement>) {
    const box = svg.current!.getBoundingClientRect();
    const px = ((event.clientX - box.left) / box.width) * W;
    const ratio = (px - M.left) / (W - M.left - M.right);
    setHover(Math.min(points.length - 1, Math.max(0, Math.round(ratio * (points.length - 1)))));
  }

  const hovered = hover === null || hover >= points.length ? null : points[hover];
  const showLegend = series.length > 1; // a single series is named by the chart's title

  return (
    <div className="chart">
      {showLegend && (
        <ul className="legend" aria-label="Legend">
          {series.map((s) => (
            <li key={s.name}>
              <span className="swatch" style={{ background: s.color }} />
              {s.name}
            </li>
          ))}
        </ul>
      )}
      <div className="chart-plot">
        <svg ref={svg} viewBox={`0 0 ${W} ${H}`} role="img" aria-label={`Line chart: ${series.map((s) => s.name).join(" and ")}`}>
          {yTicks.map((t) => (
            <g key={t}>
              <line x1={M.left} x2={W - M.right} y1={y(t)} y2={y(t)} className="grid" />
              <text x={M.left - 8} y={y(t)} className="axis" textAnchor="end" dominantBaseline="middle">
                {t >= 10000 ? `${Number((t / 1000).toFixed(1))}k` : t}
                {unit.trim() === "%" ? "%" : ""}
              </text>
            </g>
          ))}
          {ticks.map((i) => (
            <text key={i} x={x(i)} y={H - 8} className="axis" textAnchor={i === 0 ? "start" : i === points.length - 1 ? "end" : "middle"}>
              {points[i].date}
            </text>
          ))}
          {paths.map((d, s) => (
            <path key={series[s].name} d={d} fill="none" stroke={series[s].color} strokeWidth={2} strokeLinejoin="round" strokeLinecap="round" />
          ))}
          {hovered && (
            <g>
              <line x1={x(hover!)} x2={x(hover!)} y1={M.top} y2={H - M.bottom} className="crosshair" />
              {hovered.values.map(
                (v, s) => v !== null && <circle key={s} cx={x(hover!)} cy={y(v)} r={4} fill={series[s].color} stroke="#fff" strokeWidth={2} />,
              )}
            </g>
          )}
          <rect
            x={M.left}
            y={M.top}
            width={W - M.left - M.right}
            height={H - M.top - M.bottom}
            fill="transparent"
            onMouseMove={onMove}
            onMouseLeave={() => setHover(null)}
          />
        </svg>
        {hovered && (
          <div className="tooltip" style={{ left: `${(x(hover!) / W) * 100}%` }} role="status">
            <strong>{hovered.date}</strong>
            {hovered.values.every((v) => v === null) && <div>No data published</div>}
            {hovered.values.map(
              (v, s) =>
                v !== null && (
                  <div key={s}>
                    <span className="swatch" style={{ background: series[s].color }} />
                    {series[s].name}: {v.toLocaleString("en-US", { maximumFractionDigits: decimals })}
                    {unit}
                  </div>
                ),
            )}
          </div>
        )}
      </div>
    </div>
  );
}
