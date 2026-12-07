# EIA response fixtures

These files mimic the EIA v2 response envelope described at https://www.eia.gov/opendata/documentation.php
(string-typed values, `response.total` as a string, `<column>-units` fields).

They were hand-built before an API key was available, so they are **synthetic**: the numbers are
not real EIA rows. Replace them with recorded responses once a key is configured.

Exception: `error_403_invalid_key.json` is a real response, recorded on 2026-12-07 by calling
the API with a deliberately invalid key.
