const LOCAL_FORMAT = new Intl.DateTimeFormat(undefined, { dateStyle: "medium", timeStyle: "medium" });

const UTC_FORMAT = new Intl.DateTimeFormat("en-GB", {
  dateStyle: "medium",
  timeStyle: "medium",
  timeZone: "UTC",
  hour12: false,
});

/**
 * The one way the dashboard renders an instant: the viewer's local time in the text and the same
 * instant in UTC in the `title`, so hovering always answers "what time was that on the server?".
 */
export function Timestamp({ value, className }: { value: string; className?: string }) {
  const instant = new Date(value);
  const title = `${UTC_FORMAT.format(instant)} UTC`;
  return (
    <time dateTime={value} title={title} className={className}>
      {LOCAL_FORMAT.format(instant)}
    </time>
  );
}
