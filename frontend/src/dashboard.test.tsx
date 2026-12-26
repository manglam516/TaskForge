import { afterEach, expect, it, vi } from "vitest";
import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from "@testing-library/react";
import { MemoryRouter, Routes, Route } from "react-router-dom";
import { QueryClientProvider, focusManager } from "@tanstack/react-query";
import { App } from "./App";
import { client, clearSession, interval, problem } from "./shared/api";
import { Jobs, JobDetail } from "./jobs/Jobs";
import { Submit } from "./jobs/Submit";
import { Charts } from "./monitoring/Overview";
const send = vi.hoisted(() => vi.fn());
vi.mock("axios", () => ({
  default: {
    create: () => ({ request: send }),
    isAxiosError: (e: unknown) => !!e,
  },
}));
const page = { items: [], total: 20, limit: 15, offset: 0 };
function mount(node: React.ReactNode, path = "/") {
  return render(
    <QueryClientProvider client={client}>
      <MemoryRouter initialEntries={[path]}>{node}</MemoryRouter>
    </QueryClientProvider>,
  );
}
afterEach(() => {
  cleanup();
  clearSession();
  send.mockReset();
  focusManager.setFocused(undefined);
  vi.useRealTimers();
});
function signIn(role: string) {
  send
    .mockResolvedValueOnce({ data: { accessToken: "test", expiresIn: 3600 } })
    .mockResolvedValueOnce({ data: { email: "user@example.test", role } })
    .mockResolvedValue({ data: page });
  mount(<App />, "/jobs");
  expect(send).not.toHaveBeenCalled();
  fireEvent.submit(screen.getByLabelText("Email").closest("form")!);
}
it.each(["ADMIN", "USER"])(
  "protects routes and limits navigation for %s",
  async (role) => {
    signIn(role);
    await screen.findByRole("heading", { name: "My jobs" });
    expect(!!screen.queryByText("Workers")).toBe(role === "ADMIN");
    fireEvent.click(screen.getByLabelText("Sign out"));
    expect(screen.getByLabelText("Password")).toBeTruthy();
  },
);
it("clears authenticated views on expiry", async () => {
  signIn("USER");
  await screen.findByText("No records to show");
  send.mockRejectedValueOnce({ response: { status: 401 } });
  fireEvent.click(screen.getByLabelText("Refresh"));
  await screen.findByText(/Session ended/);
  expect(client.getQueryCache().getAll()).toHaveLength(0);
});
it("redacts problem detail and retains machine code", () => {
  const error = problem({
    response: {
      status: 409,
      data: { detail: "private input", code: "IDEMPOTENCY_CONFLICT" },
    },
  });
  expect(error).toContain("IDEMPOTENCY_CONFLICT");
  expect(error).not.toContain("private input");
});
it("sends explicit UTC timestamps and a separate idempotency header", async () => {
  send.mockResolvedValue({ data: { id: "8" } });
  mount(<Submit />);
  fireEvent.change(screen.getByLabelText("Timing"), {
    target: { value: "TIMESTAMP" },
  });
  fireEvent.change(screen.getByLabelText("Run at (UTC)"), {
    target: { value: "2030-02-01T12:00" },
  });
  fireEvent.change(screen.getByLabelText(/Idempotency/), {
    target: { value: "my-key" },
  });
  fireEvent.click(screen.getByText("Submit job"));
  await waitFor(() =>
    expect(send).toHaveBeenCalledWith(
      expect.objectContaining({
        headers: { "Idempotency-Key": "my-key" },
        data: expect.objectContaining({
          timing: { mode: "TIMESTAMP", at: "2030-02-01T12:00:00.000Z" },
        }),
      }),
    ),
  );
});
it.each([
  ["FAILED", "Replay job"],
  ["RETRY_PENDING", "Cancel job"],
  ["RUNNING", ""],
])("shows eligible actions for %s", async (state, label) => {
  send
    .mockResolvedValueOnce({
      data: { state, id: "1", type: "DEMO_TASK", priority: "HIGH" },
    })
    .mockResolvedValue({ data: page });
  mount(
    <Routes>
      <Route path="/jobs/:id" element={<JobDetail />} />
    </Routes>,
    "/jobs/1",
  );
  await screen.findByText("Attempt history");
  expect(screen.queryByText(/^(Replay|Cancel) job$/)?.textContent ?? "").toBe(
    label,
  );
});
it("preserves filters through pagination and resets offset on changes", async () => {
  send.mockResolvedValue({ data: page });
  mount(<Jobs />);
  await screen.findByLabelText("Next page");
  fireEvent.change(screen.getByLabelText("Status"), {
    target: { value: "FAILED" },
  });
  await screen.findByLabelText("Next page");
  fireEvent.click(screen.getByLabelText("Next page"));
  expect(send.mock.lastCall?.[0].url).toContain(
    "offset=15&limit=15&status=FAILED",
  );
  fireEvent.change(screen.getByLabelText("Priority"), {
    target: { value: "HIGH" },
  });
  expect(send.mock.lastCall?.[0].url).toContain(
    "offset=0&limit=15&status=FAILED&priority=HIGH",
  );
});
it("pauses hidden reads, avoids overlap and aborts on unmount", async () => {
  vi.useFakeTimers();
  send
    .mockResolvedValueOnce({ data: page })
    .mockImplementation(() => new Promise(() => {}));
  const view = mount(<Jobs />);
  await act(async () => {
    await vi.advanceTimersByTimeAsync(100);
    focusManager.setFocused(false);
    await vi.advanceTimersByTimeAsync(interval * 2);
  });
  expect(send).toHaveBeenCalledTimes(1);
  await act(async () => {
    focusManager.setFocused(true);
    await vi.advanceTimersByTimeAsync(interval * 3);
  });
  expect(send).toHaveBeenCalledTimes(2);
  view.unmount();
  expect(send.mock.lastCall?.[0].signal.aborted).toBe(true);
});
it("renders real zero counts with empty charts", () => {
  mount(
    <Charts
      stats={{ overview: [], timeseries: [] }}
      days={7}
      now={Date.now()}
    />,
  );
  expect(screen.getAllByText("0")).toHaveLength(4);
  expect(screen.getAllByText("No records to show")).toHaveLength(2);
});
it("keeps the last page visible on transient failure and recovers", async () => {
  send
    .mockResolvedValueOnce({ data: page })
    .mockRejectedValueOnce({ response: { status: 503 } })
    .mockResolvedValue({ data: page });
  mount(<Jobs />);
  await screen.findByText("No records to show");
  await act(async () => {
    await client.refetchQueries();
  });
  await screen.findByRole("alert");
  expect(screen.getByText("No records to show")).toBeTruthy();
  fireEvent.click(screen.getByText("Retry"));
  await waitFor(() => expect(screen.queryByRole("alert")).toBeNull());
});
it("blocks repeat submissions while the first command is pending", () => {
  send.mockImplementation(() => new Promise(() => {}));
  mount(<Submit />);
  const submit = screen.getByText("Submit job");
  fireEvent.click(submit);
  fireEvent.click(submit);
  expect(send).toHaveBeenCalledTimes(1);
});
it("keeps axios credentials and payloads out of cached errors", async () => {
  send.mockRejectedValue({
    config: {
      headers: { Authorization: "sensitive-header" },
      data: "sensitive-body",
    },
    response: { status: 503 },
  });
  mount(<Jobs />);
  await screen.findByRole("alert");
  const error = client.getQueryCache().getAll()[0].state.error;
  expect(error?.message).toContain("Service unavailable");
  expect(error).not.toHaveProperty("config");
});
it("clears the session when a previously authorized role loses access", async () => {
  signIn("ADMIN");
  await screen.findByText("No records to show");
  send.mockRejectedValueOnce({ response: { status: 403 } });
  fireEvent.click(screen.getByLabelText("Refresh"));
  await screen.findByText(/Session ended/);
  expect(screen.queryByText("Workers")).toBeNull();
});
it("expires an idle session without another request", async () => {
  vi.useFakeTimers();
  signIn("USER");
  await act(async () => {
    await vi.advanceTimersByTimeAsync(100);
  });
  fireEvent.click(screen.getByText("Account"));
  await act(async () => {
    await vi.advanceTimersByTimeAsync(3600000);
  });
  expect(screen.getByText(/Session expired/)).toBeTruthy();
  expect(client.getQueryCache().getAll()).toHaveLength(0);
});
