import { Navigate, Outlet, Route, Routes, useLocation } from "react-router-dom";
import { useAuth } from "./auth";
import { Layout } from "./components/Layout";
import { DatasetPage } from "./pages/DatasetPage";
import { InsightPage } from "./pages/InsightPage";
import { LoginPage } from "./pages/LoginPage";
import { QueryPage } from "./pages/QueryPage";
import { RefreshPage } from "./pages/RefreshPage";

/**
 * Sends anyone without a session to the login page, remembering where they were going.
 * This is navigation, not security: the backend checks the token on every call and decides
 * what each role may read. Hiding a page here only avoids showing a screen full of errors.
 */
function RequireSession() {
  const { session } = useAuth();
  const location = useLocation();
  if (!session) {
    return <Navigate to="/login" replace state={{ from: location.pathname }} />;
  }
  return <Outlet />;
}

export function App() {
  return (
    <Routes>
      <Route path="/login" element={<LoginPage />} />
      <Route element={<RequireSession />}>
        <Route element={<Layout />}>
          <Route index element={<Navigate to="/insight" replace />} />
          <Route path="insight" element={<InsightPage />} />
          <Route path="datasets/:name" element={<DatasetPage />} />
          <Route path="query" element={<QueryPage />} />
          <Route path="refresh" element={<RefreshPage />} />
          <Route path="*" element={<p className="state">There is no page at this address.</p>} />
        </Route>
      </Route>
    </Routes>
  );
}
