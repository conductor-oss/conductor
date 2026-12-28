export const activeFilterGroups = [
  { title: "Active", value: "yes" },
  { title: "Inactive", value: "no" },
  { title: "Both", value: "all" },
];

// Paused rows used to be greyed out wholesale (#949494 text, a lightened link)
// on top of the Status chip that already says "Inactive". That dimming read as
// "disabled" on rows you can still open, pause and resume, it stated the same
// thing a third time, and it measured 3.03:1 against white -- under the 4.5:1
// AA floor for body text. The chip is now the single signal, so the colours
// those rows needed are gone.
