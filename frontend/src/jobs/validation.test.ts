import { expect, it } from "vitest";
import { payload, recurrence } from "./validation";
function fields(values: Record<string, string>) {
  const form = new FormData();
  for (const [k, v] of Object.entries(values)) form.set(k, v);
  return form;
}
it("keeps exact decimal report inputs", () => {
  expect(
    JSON.stringify(
      payload(
        "REPORT_GENERATION",
        fields({ amounts: "1234567891234567.89\n0.1" }),
      ),
    ),
  ).toBe('{"rows":[{"amount":1234567891234567.89},{"amount":0.1}]}');
  expect(() =>
    payload("REPORT_GENERATION", fields({ amounts: "1e6" })),
  ).toThrow();
});
it("rejects width changes and quotes in CSV", () => {
  for (const csv of ["x,y\n1", '"x"\n1', "a,b"])
    expect(() => payload("CSV_PROCESSING", fields({ csv }))).toThrow();
  expect(payload("CSV_PROCESSING", fields({ csv: "x\n2" }))).toEqual({
    csv: "x\n2",
  });
});
it("validates notification fields", () => {
  for (const [recipient, message] of [
    ["?", "ok"],
    ["test", "   "],
  ])
    expect(() =>
      payload("NOTIFICATION", fields({ recipient, message })),
    ).toThrow();
});
it("bounds demo execution and retry settings", () => {
  for (const [duration, fail] of [
    ["1001", "0"],
    ["1000", "2"],
  ])
    expect(() =>
      payload(
        "DEMO_TASK",
        fields({ duration, fail, timeout: "1", attempts: "1" }),
      ),
    ).toThrow();
});
it("requires a fixed second and preserves IANA zones", () => {
  expect(recurrence("0 0 9 * * *", "America/New_York").zone).toBe(
    "America/New_York",
  );
  expect(() => recurrence("* * * * * *", "UTC")).toThrow();
  expect(() => recurrence("0 * * * * *", "Invalid/Zone")).toThrow();
});
