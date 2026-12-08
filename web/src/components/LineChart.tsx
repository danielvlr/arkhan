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

const W = 880;
const H = 320;
const M = { top: 16, right: 16, bottom: 28, left: 48 };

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
export function LineChart({ points, series, unit }: { points: Point[]; series: Series[]; unit: string }) {
  const [hover, setHover] = useState<number | null>(null);
  const svg = useRef<SVGSVGElement>(null);

  const { x, y, yTicks, paths, ticks } = useMemo(() => {
    const max = Math.max(1, ...points.flatMap((p) => p.values.filter((v): v is number => v !== null)));
    const step = niceStep(max);
    const yMax = Math.ceil(max / step) * step;
    const innerW = W - M.left - M.right;
    const innerH = H - M.top - M.bottom;
    const x = (i: number) => M.left + (points.length <= 1 ? innerW / 2 : (i / (points.length - 1)) * innerW);
    const y = (v: number) => M.top + innerH - (v / yMax) * innerH;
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
    const yTicks = Array.from({ length: Math.round(yMax / step) + 1 }, (_, k) => Number((k * step).toFixed(6)));
    return { x, y, yTicks, paths, ticks };
  }, [points, series]);

  function onMove(event: MouseEvent<SVGRectElement>) {
    const box = svg.current!.getBoundingClientRect();
    const px = ((event.clientX - box.left) / box.width) * W;
    const ratio = (px - M.left) / (W - M.left - M.right);
    setHover(Math.min(points.length - 1, Math.max(0, Math.round(ratio * (points.length - 1)))));
  }

  const hovered = hover === null ? null : points[hover];

  return (
    <div className="chart">
      <ul className="legend" aria-label="Legend">
        {series.map((s) => (
          <li key={s.name}>
            <span className="swatch" style={{ background: s.color }} />
            {s.name}
          </li>
        ))}
      </ul>
      <div className="chart-plot">
        <svg ref={svg} viewBox={`0 0 ${W} ${H}`} role="img" aria-label={`Line chart: ${series.map((s) => s.name).join(" and ")}`}>
          {yTicks.map((t) => (
            <g key={t}>
              <line x1={M.left} x2={W - M.right} y1={y(t)} y2={y(t)} className="grid" />
              <text x={M.left - 8} y={y(t)} className="axis" textAnchor="end" dominantBaseline="middle">
                {t}
                {unit}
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
                    {series[s].name}: {v.toFixed(2)}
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
