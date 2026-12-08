import type { Cell, Column } from "../api";

const NUMERIC = /^(DOUBLE|FLOAT|REAL|DECIMAL|BIGINT|HUGEINT|INTEGER|SMALLINT|TINYINT|UBIGINT|UINTEGER)/i;

function format(value: Cell, type: string): string {
  if (value === null) return "—";
  if (typeof value === "number" && /^(DOUBLE|FLOAT|REAL|DECIMAL)/i.test(type)) {
    return value.toLocaleString("en-US", { maximumFractionDigits: 4 });
  }
  return String(value);
}

export function DataTable({ columns, rows, caption }: { columns: Column[]; rows: Cell[][]; caption: string }) {
  return (
    <div className="table-scroll">
      <table className="data">
        <caption className="sr-only">{caption}</caption>
        <thead>
          <tr>
            {columns.map((column) => (
              <th key={column.name} scope="col" title={column.description} className={NUMERIC.test(column.type) ? "num" : ""}>
                {column.name}
                <span className="type">{column.type}</span>
              </th>
            ))}
          </tr>
        </thead>
        <tbody>
          {rows.map((row, i) => (
            <tr key={i}>
              {row.map((value, j) => (
                <td key={j} className={(NUMERIC.test(columns[j].type) ? "num" : "") + (value === null ? " null" : "")}>
                  {format(value, columns[j].type)}
                </td>
              ))}
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}
