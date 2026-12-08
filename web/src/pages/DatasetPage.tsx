import { useEffect, useState, type FormEvent } from "react";
import { useParams } from "react-router-dom";
import { api } from "../api";
import { DataTable } from "../components/DataTable";
import { Empty, Failure, Loading } from "../components/States";
import { useAsync } from "../useAsync";

const PAGE_SIZE = 50;

interface Filters {
  from: string;
  to: string;
  facility: string;
}

const NO_FILTERS: Filters = { from: "", to: "", facility: "" };

export function DatasetPage() {
  const { name = "" } = useParams();
  // "draft" is what is typed in the form; "applied" is what the table is showing.
  const [draft, setDraft] = useState<Filters>(NO_FILTERS);
  const [applied, setApplied] = useState<Filters>(NO_FILTERS);
  const [page, setPage] = useState(0);

  useEffect(() => {
    setDraft(NO_FILTERS);
    setApplied(NO_FILTERS);
    setPage(0);
  }, [name]);

  const dataset = useAsync(() => api.dataset(name), [name]);
  const rows = useAsync(
    () =>
      api.rows(name, {
        from: applied.from || undefined,
        to: applied.to || undefined,
        facility: applied.facility || undefined,
        page,
        size: PAGE_SIZE,
      }),
    [name, applied, page],
  );

  function apply(event: FormEvent) {
    event.preventDefault();
    setPage(0);
    setApplied(draft);
  }

  if (dataset.loading) return <Loading what="Loading dataset" />;
  if (dataset.error) return <Failure error={dataset.error} onRetry={dataset.reload} />;
  const info = dataset.data!;
  const canFilter = info.filterByPeriod || info.filterByFacility;

  return (
    <section>
      <header className="page-header">
        <h2>{info.title}</h2>
        <p className="muted">
          <code>{info.name}</code> · {info.grain}
          {info.rowCount != null && <> · {info.rowCount.toLocaleString("en-US")} rows</>}
        </p>
        <p>{info.description}</p>
      </header>

      <details>
        <summary>Columns ({info.columns.length})</summary>
        <table className="data columns">
          <thead>
            <tr>
              <th scope="col">Column</th>
              <th scope="col">Type</th>
              <th scope="col">Description</th>
            </tr>
          </thead>
          <tbody>
            {info.columns.map((column) => (
              <tr key={column.name}>
                <td>
                  <code>{column.name}</code>
                </td>
                <td>{column.type}</td>
                <td>{column.description}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </details>

      {canFilter && (
        <form className="filters" onSubmit={apply} aria-label="Filters">
          {info.filterByPeriod && (
            <>
              <label>
                From
                <input type="date" value={draft.from} onChange={(e) => setDraft({ ...draft, from: e.target.value })} />
              </label>
              <label>
                To
                <input type="date" value={draft.to} onChange={(e) => setDraft({ ...draft, to: e.target.value })} />
              </label>
            </>
          )}
          {info.filterByFacility && (
            <label>
              Facility id
              <input
                value={draft.facility}
                onChange={(e) => setDraft({ ...draft, facility: e.target.value })}
                placeholder="e.g. 46"
                size={10}
              />
            </label>
          )}
          <button type="submit">Apply</button>
          <button
            type="button"
            className="secondary"
            onClick={() => {
              setDraft(NO_FILTERS);
              setApplied(NO_FILTERS);
              setPage(0);
            }}
          >
            Clear
          </button>
        </form>
      )}

      {rows.error && <Failure error={rows.error} onRetry={rows.reload} />}
      {rows.loading && !rows.data && <Loading what="Loading rows" />}
      {rows.data && !rows.error && (
        <div aria-busy={rows.loading}>
          {rows.data.totalRows === 0 ? (
            <Empty>No rows match these filters.</Empty>
          ) : (
            <>
              <DataTable columns={rows.data.columns} rows={rows.data.rows} caption={`Rows of ${info.name}`} />
              <div className="pager">
                <button type="button" className="secondary" disabled={page === 0 || rows.loading} onClick={() => setPage(page - 1)}>
                  Previous
                </button>
                <span>
                  Page {rows.data.page + 1} of {rows.data.totalPages.toLocaleString("en-US")} ·{" "}
                  {rows.data.totalRows.toLocaleString("en-US")} rows
                </span>
                <button
                  type="button"
                  className="secondary"
                  disabled={page + 1 >= rows.data.totalPages || rows.loading}
                  onClick={() => setPage(page + 1)}
                >
                  Next
                </button>
              </div>
            </>
          )}
        </div>
      )}
    </section>
  );
}
