import { decimalJSON } from "../shared/api";
import type { Template } from "../shared/contracts";
export function payload(type: Template["type"], data: FormData) {
  const field = (name: string) => String(data.get(name) ?? "");
  switch (type) {
    case "DEMO_TASK": {
      const durationMs = Number(field("duration")),
        failFirstAttempts = Number(field("fail"));
      if (
        !Number.isInteger(durationMs) ||
        durationMs < 0 ||
        durationMs > Number(field("timeout")) * 1000 ||
        !Number.isInteger(failFirstAttempts) ||
        failFirstAttempts < 0 ||
        failFirstAttempts > Number(field("attempts"))
      )
        throw Error(
          "Duration must fit the timeout and failures must fit the attempt budget.",
        );
      return { durationMs, failFirstAttempts };
    }
    case "NOTIFICATION": {
      const recipient = field("recipient"),
        message = field("message");
      if (
        !/^[a-zA-Z0-9_@.+-]{1,128}$/.test(recipient) ||
        !message.trim() ||
        message.length > 4096
      )
        throw Error("Enter a valid recipient and a nonblank message.");
      return { recipient, message };
    }
    case "CSV_PROCESSING": {
      const csv = field("csv").replace(/\r\n/g, "\n").replace(/\n$/, "");
      const rows = csv.split("\n").map((row) => row.split(",")),
        width = rows[0].length;
      if (
        /["\r]/.test(csv) ||
        rows.length < 2 ||
        rows.length > 1001 ||
        width > 64 ||
        rows[0].some((v) => !v.trim()) ||
        rows.some((r) => r.length !== width || r.some((v) => v.length > 4096))
      )
        throw Error(
          "Use unquoted CSV with headers, up to 64 columns, 1–1,000 equal-width data rows and fields up to 4,096 characters.",
        );
      return { csv };
    }
    case "REPORT_GENERATION": {
      const amounts = field("amounts").trim().split("\n");
      if (amounts.length > 1000) throw Error("Enter at most 1,000 rows.");
      return {
        rows: amounts.map((line) => {
          const value = line.trim();
          if (
            !/^-?(0|[1-9]\d*)(\.\d{1,12})?$/.test(value) ||
            value.replace(/[-.]/g, "").replace(/^0+/, "").length > 18
          )
            throw Error(
              "Use one decimal per line with up to 18 significant digits and 12 decimal places.",
            );
          return { amount: decimalJSON.rawJSON(value) };
        }),
      };
    }
  }
}
export function recurrence(cron: string, zone: string) {
  if (!/^([0-5]?\d)(\s+\S+){5}$/.test(cron))
    throw Error(
      "Use six Spring cron fields starting with a fixed second (0–59).",
    );
  try {
    new Intl.DateTimeFormat("en", { timeZone: zone });
  } catch {
    throw Error("Use an IANA time zone such as Asia/Kolkata.");
  }
  return { cron, zone };
}
