import { lazy, Suspense, useEffect, useRef, useState } from "react";
import {
  Link,
  NavLink,
  Route,
  Routes,
  useLocation,
  useParams,
  useNavigate,
  Navigate,
} from "react-router-dom";
import {
  Boxes,
  CalendarClock,
  LayoutDashboard,
  UserRound,
  Server,
  Shield,
  Users,
  ArchiveX,
  Menu,
  LogOut,
  Plus,
  RefreshCw,
  Layers,
} from "lucide-react";
import { Brand, Login } from "./auth/Login";
import { client, clearSession } from "./shared/api";
import { Fields, time } from "./shared/ui";
import type { Account } from "./shared/contracts";
import { Jobs, JobDetail } from "./jobs/Jobs";
import { Submit } from "./jobs/Submit";
import { Schedules, ScheduleDetail } from "./jobs/Schedules";
import { Accounts, Workers } from "./monitoring/Admin";
const Overview = lazy(() =>
  import("./monitoring/Overview").then((m) => ({ default: m.Overview })),
);
export function App() {
  const [me, set] = useState<Account>(),
    [message, show] = useState("");
  const navigate = useNavigate();
  useEffect(() => {
    function end(e: Event) {
      set(undefined);
      show((e as CustomEvent).detail);
      navigate("/", { replace: true });
    }
    window.addEventListener("sessionEnd", end);
    return () => window.removeEventListener("sessionEnd", end);
  }, [navigate]);
  return me ? <Workspace me={me} /> : <Login message={message} onLogin={set} />;
}
function ResourceRoute({ children }: { children: React.ReactNode }) {
  const { id } = useParams();
  return id && /^[1-9][0-9]*$/.test(id) ? (
    children
  ) : (
    <Navigate to="/" replace />
  );
}
function Workspace({ me }: { me: Account }) {
  const menu = useRef<HTMLButtonElement>(null);
  const admin = me.role === "ADMIN";
  const { pathname } = useLocation();
  const [open, toggle] = useState(false),
    [notice, show] = useState("");
  useEffect(() => {
    let timer: number;
    function notify(e: Event) {
      show((e as CustomEvent).detail);
      clearTimeout(timer);
      timer = window.setTimeout(() => show(""), 3500);
    }
    window.addEventListener("notice", notify);
    return () => {
      clearTimeout(timer);
      window.removeEventListener("notice", notify);
    };
  }, []);
  const personal = [
    ["/", LayoutDashboard, "Overview", <Overview />],
    ["/jobs", Boxes, "My jobs", <Jobs />],
    ["/schedules", CalendarClock, "Schedules", <Schedules />],
    [
      "/account",
      UserRound,
      "Account",
      <section className="panel">
        <Fields
          data={{
            Email: me.email,
            Role: me.role,
            Status: me.status,
            ID: me.id,
            Created: time(me.createdAt),
          }}
        />
      </section>,
    ],
  ] as const;
  const system = [
    ["/admin", Shield, "System overview", <Overview admin />],
    ["/admin/jobs", Layers, "All jobs", <Jobs admin />],
    ["/admin/dead-letter", ArchiveX, "Dead letters", <Jobs admin dead />],
    ["/admin/workers", Server, "Workers", <Workers />],
    ["/admin/users", Users, "Users", <Accounts me={me} />],
  ] as const;
  const pages = [...personal, ...(admin ? system : [])];
  function nav(items: typeof personal | typeof system) {
    return items.map(([to, Icon, label]) => (
      <NavLink
        key={to}
        to={to}
        end={to === "/admin"}
        onClick={() => toggle(false)}
      >
        <Icon />
        {label}
      </NavLink>
    ));
  }
  const title =
    pages.find(([path]) => path === pathname)?.[2] ??
    (pathname === "/new"
      ? "New job"
      : pathname.endsWith("/edit")
        ? "Edit schedule"
        : pathname.startsWith("/schedules/")
          ? "Schedule details"
          : "Job details");
  return (
    <div
      className="shell"
      onKeyDown={(e) => {
        if (open && e.key === "Escape") {
          toggle(false);
          menu.current?.focus();
        }
      }}
    >
      <header>
        <button
          ref={menu}
          className="menu"
          aria-label="Menu"
          aria-controls="sidebar"
          aria-expanded={open}
          onClick={() => toggle(!open)}
        >
          <Menu />
        </button>
        <span>
          {pathname.startsWith("/admin") ? "Administration" : "Workspace"}
        </span>
        <div className="grow" />
        <Link className="truncate" to="/account">
          {me.email}
        </Link>
        <button onClick={() => clearSession()} aria-label="Sign out">
          <LogOut />
        </button>
      </header>
      <aside id="sidebar" className={open ? "open" : ""}>
        <Brand />
        <nav>
          <h3>Workspace</h3>
          {nav(personal)}
          {admin && (
            <>
              <h3>Administration</h3>
              {nav(system)}
            </>
          )}
        </nav>
      </aside>
      <main onClick={() => toggle(false)}>
        <div className="row mb-6">
          <h1 className="grow">{title}</h1>
          {pathname !== "/new" && (
            <>
              <button
                aria-label="Refresh"
                onClick={() =>
                  client.refetchQueries(
                    { type: "active" },
                    { cancelRefetch: false },
                  )
                }
              >
                <RefreshCw />
              </button>
              <Link className="primary" to="/new">
                <Plus /> New job
              </Link>
            </>
          )}
        </div>
        {notice && (
          <div role="status" className="toast">
            {notice}
          </div>
        )}
        <Suspense fallback={<div className="skeleton" />}>
          <Routes>
            {pages.map(([path, , , element]) => (
              <Route key={path} path={path} element={element} />
            ))}
            <Route path="/new" element={<Submit />} />
            <Route
              path="/jobs/:id"
              element={
                <ResourceRoute>
                  <JobDetail />
                </ResourceRoute>
              }
            />
            <Route
              path="/schedules/:id"
              element={
                <ResourceRoute>
                  <ScheduleDetail />
                </ResourceRoute>
              }
            />
            <Route
              path="/schedules/:id/edit"
              element={
                <ResourceRoute>
                  <ScheduleDetail edit />
                </ResourceRoute>
              }
            />
            {admin && (
              <Route
                path="/admin/jobs/:id"
                element={
                  <ResourceRoute>
                    <JobDetail admin />
                  </ResourceRoute>
                }
              />
            )}
            <Route path="*" element={<Navigate to="/" replace />} />
          </Routes>
        </Suspense>
      </main>
    </div>
  );
}
