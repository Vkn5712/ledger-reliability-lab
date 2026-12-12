#!/usr/bin/env bash
# Turns a game-day result.json into a Markdown summary.
set -euo pipefail
jq -r '
  def secs: if . == null then "never" else "\(.)s" end;
  "## Game day: \(.title)\n",
  "Injected at \(.injected_at) after a \(.baseline_s)s healthy baseline. Result: **\(if .passed then "passed" else "FAILED" end)**\n",
  "| Alert | Fired after injection | Cleared after the fix |",
  "|---|---|---|",
  (.alerts[] | "| \(.alert) | \(.fired_after_s | secs) | \(.cleared_after_fix_s | secs) |"),
  "",
  "- Fix applied \(.mitigated_after_s)s after injection; API healthy again \(.recovered_after_fix_s | secs) after the fix.",
  "- Alerts firing at the worst point: \(if (.firing_at_peak | length) > 0 then (.firing_at_peak | join(", ")) else "none" end).",
  "- Requests from injection to all-clear (\(.window_s)s): \(.requests.total) total, \(.requests.failed_5xx) failed with 5xx, \(.requests.slower_than_500ms) slower than 500 ms.",
  "- Notifications sent: \(if (.notifications | length) > 0 then ([.notifications[] | "\(.receiver)/\(.status): \(.alerts | join("+"))"] | join("; ")) else "none" end).",
  "- Watchdog heartbeats received: \(.watchdog_heartbeats).",
  (if (.failures | length) > 0 then "\n**Failures:**\n" + ([.failures[] | "- " + .] | join("\n")) else empty end),
  ""
' "$1"
