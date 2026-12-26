import { useState } from "react";
import { Layers } from "lucide-react";
import { login, problem, request } from "../shared/api";
import type { Account } from "../shared/contracts";
export function Brand() {
  return (
    <strong className="brand">
      <Layers />
      TaskForge
    </strong>
  );
}
export function Login({
  onLogin,
  message,
}: {
  onLogin: (a: Account) => void;
  message: string;
}) {
  const [register, toggle] = useState(false),
    [busy, set] = useState(false),
    [error, show] = useState(""),
    [created, success] = useState(false);
  return (
    <main className="auth">
      <form
        className="panel stack"
        onSubmit={async (e) => {
          e.preventDefault();
          if (busy) return;
          const form = e.currentTarget,
            fields = new FormData(form),
            credentials = {
              email: String(fields.get("email")),
              password: String(fields.get("password")),
            };
          if (new TextEncoder().encode(credentials.password).length > 72)
            return show("Password exceeds 72 UTF-8 bytes.");
          set(true);
          show("");
          try {
            if (register) {
              await request("/auth/register", "POST", credentials);
              success(true);
              toggle(false);
              form.reset();
            } else onLogin(await login(credentials));
          } catch (e) {
            show(problem(e));
          } finally {
            set(false);
          }
        }}
      >
        <Brand />
        <h1>{register ? "Create account" : "Sign in"}</h1>
        {created ? (
          <p role="status">Account created. Sign in to continue.</p>
        ) : (
          message && <p>{message}</p>
        )}
        <label>
          Email
          <input
            name="email"
            type="email"
            autoComplete="username"
            required
            maxLength={254}
          />
        </label>
        <label>
          Password
          <input
            name="password"
            autoComplete={register ? "new-password" : "current-password"}
            required
            type="password"
            minLength={12}
            maxLength={72}
          />
        </label>
        {register && <small>12 characters minimum, up to 72 UTF-8 bytes</small>}
        {error && <div role="alert">{error}</div>}
        <button disabled={busy} className="primary">
          {register ? "Register" : "Sign in"}
        </button>
        <button
          disabled={busy}
          type="button"
          onClick={() => {
            toggle(!register);
            show("");
            success(false);
          }}
        >
          {register ? "Back to sign in" : "Create account"}
        </button>
      </form>
    </main>
  );
}
