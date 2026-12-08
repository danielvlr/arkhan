export interface Bar {
  label: string;
  value: number;
}

/**
 * Horizontal bars for a ranking: label, thin bar from a shared zero baseline, value at the tip.
 * One hue, because the bars differ in magnitude only; the labels carry the identity.
 */
export function BarChart({ bars, unit, color = "#257de0" }: { bars: Bar[]; unit: string; color?: string }) {
  const max = Math.max(...bars.map((bar) => bar.value), 0);
  return (
    <ol className="bars">
      {bars.map((bar) => (
        <li key={bar.label} title={`${bar.label}: ${bar.value.toLocaleString("en-US")} ${unit}`}>
          <span className="bar-label">{bar.label}</span>
          <span className="bar-track">
            <span className="bar-fill" style={{ width: `${max > 0 ? (bar.value / max) * 100 : 0}%`, background: color }} />
          </span>
          <span className="bar-value">
            {bar.value.toLocaleString("en-US", { maximumFractionDigits: 1 })} {unit}
          </span>
        </li>
      ))}
    </ol>
  );
}
