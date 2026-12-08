# Product notes

## Who it is for

Someone who follows the U.S. nuclear fleet and today exports EIA data into spreadsheets by
hand. They want to trust a number before they repeat it.

## Stories added to the brief

- **As an Analyst, I want to see why a number might mislead me, next to the number.** The
  US-08 view shows the metric's caveats on the same screen (seasonal capacity, units listed long
  after they stopped, units missing from the publication), and a second line with long-dead
  units removed. Came from the data, not from the brief: the share falls from 11.0% to 6.8%
  overnight on 2013-01-01 with no change at any plant.
- **As an Analyst, I want a day EIA did not publish to look like a hole, not like a smooth
  line.** The chart breaks; the table shows a dash.
- **As an Admin, I want to know what a refresh actually did.** The outcome lists rows fetched,
  rejected, new and changed per route, and the data-quality findings after the rebuild.
- **As any user, I want "you may not see this" to be different from "this is broken".** A 403
  has its own state and wording everywhere.

## UX decisions

- **One filter bar drives every chart.** Range, granularity and facility are a single state;
  the line charts come from one query and share a crosshair, so the user never has to wonder
  whether two charts are showing the same thing.
- **The metric is the home page.** It is the one thing all three personas can read, and the
  answer to "what is happening in the fleet today".
- **The sidebar lists only what you can open.** A Viewer sees two datasets and no hint that
  others exist. Typing a URL for another one gets a clear "not allowed".
- **Filters apply on a button, not on every keystroke.** Each change is a backend query over
  up to 718,000 rows; a half-typed date should not fire one.
- **SQL errors are shown verbatim, with their code.** The person typing SQL can read
  "Only SELECT statements are allowed" and does not need it softened.
- **Results that were cut say so in a warning**, with what to do about it.
- **Time ranges change the grain** (daily, weekly, monthly), and weekly and monthly values are
  recomputed as a ratio of sums, the same definition as the daily metric.
- **No chart library, no component library.** One chart and a few forms did not justify the
  dependencies, and everything on screen is code that can be explained line by line.

## Left out

- SQL autocomplete, saved queries, sharing a query by link.
- Facility names in filters and in the generator table (ids only; names are one join away in
  SQL).
- Comparing two facilities, or two periods, side by side on the dashboard.
- A view of the data-quality findings and the reconciliation, which today are datasets you
  browse like any other.
- Dark theme, mobile layout beyond "does not break".
- Pagination of SQL results and a result cache.
- User management of any kind.

## What I would build next

1. **A data-quality page.** The checks already run on every refresh; an Analyst should see
   "what changed since yesterday" without writing SQL.
2. **Drill-down from the chart**: click a day, see which units were offline.
3. **Annotations on the chart** for the events that move the number without anything
   happening (delistings, the two seasonal rating changes).
4. **History of revisions**, so that a refresh that changes a past value shows the before and
   after instead of overwriting it.
5. **Scheduled refresh with an alert when a check fires**, once there is somewhere to send it.
