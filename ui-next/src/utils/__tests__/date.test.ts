import {
  addMinutes,
  addMinutesToDate,
  commonlyUsedDateTime,
  convertToDateInTimeZone,
  convertToDateObject,
  DATE_FORMAT,
  DateAdapter,
  dateToEpoch,
  differenceInDays,
  durationRenderer,
  EXPECTED_DATE_FORMAT,
  formatDate,
  formatDateTo24Hrs,
  formatInTimeZone,
  formatRelativeDuration,
  formatToDateTimeString,
  formatUnixTimeToTimeString,
  getCombineDateTime,
  getCurrentUnixTimestamp,
  getDateTime,
  getDifferenceInSeconds,
  getEndOfDayTime,
  getMomentStyleOffset,
  getRefreshRate,
  getSearchDateTime,
  getStartOfDayTime,
  getTimeRangeTimestamps,
  getTimeZoneAbbreviation,
  getTimeZoneNames,
  getUnixTimestampHoursAgo,
  guessUserTimeZone,
  humanizeDuration,
  maybeFormatDate,
  parse,
  parseDateInTimeZone,
  printableUpdatedTime,
  startOfCurrentHour,
  timestampRenderer,
  timestampRendererLocal,
} from "utils/date";

// Every expectation in this file must hold no matter which timezone the
// machine running the tests is in. Verify with e.g.
//   TZ=UTC npx vitest run src/utils/__tests__/date.test.ts
//   TZ=America/Los_Angeles npx vitest run src/utils/__tests__/date.test.ts
//   TZ=Asia/Kolkata npx vitest run src/utils/__tests__/date.test.ts

// Instants on either side of US daylight saving time.
const WINTER = new Date("2026-01-15T12:00:00Z");
const SUMMER = new Date("2026-07-15T12:00:00Z");

describe("getMomentStyleOffset", () => {
  it.each([
    ["UTC", WINTER, "+00:00"],
    ["Asia/Kolkata", WINTER, "+05:30"],
    ["Asia/Kathmandu", WINTER, "+05:45"],
    ["Asia/Tokyo", WINTER, "+09:00"],
    ["America/Los_Angeles", WINTER, "-08:00"],
    ["America/Los_Angeles", SUMMER, "-07:00"],
    ["America/St_Johns", WINTER, "-03:30"],
    ["Europe/London", SUMMER, "+01:00"],
  ])("returns the offset of %s, not the machine's", (zone, date, expected) => {
    expect(getMomentStyleOffset(zone, date)).toBe(expected);
  });
});

describe("parseDateInTimeZone", () => {
  it.each([
    ["2026-01-15T09:00:00", "Asia/Kolkata", "2026-01-15T03:30:00.000Z"],
    ["2026-01-15T09:00:00", "America/New_York", "2026-01-15T14:00:00.000Z"],
    // Same wall time in summer is an hour earlier in UTC (EDT is UTC-4).
    ["2026-07-15T09:00:00", "America/New_York", "2026-07-15T13:00:00.000Z"],
    ["2026-01-15 09:00:00", "America/New_York", "2026-01-15T14:00:00.000Z"],
  ])("treats %s as wall time in %s", (input, zone, expected) => {
    expect(parseDateInTimeZone(input, zone).toISOString()).toBe(expected);
  });

  it("ignores the zone when the string already has Z", () => {
    expect(
      parseDateInTimeZone(
        "2026-01-15T09:00:00Z",
        "America/New_York",
      ).toISOString(),
    ).toBe("2026-01-15T09:00:00.000Z");
  });

  it("ignores the zone when the string already has an offset", () => {
    expect(
      parseDateInTimeZone(
        "2026-01-15T09:00:00+02:00",
        "America/New_York",
      ).toISOString(),
    ).toBe("2026-01-15T07:00:00.000Z");
  });

  it("resolves a wall time skipped by spring-forward DST", () => {
    // 02:30 doesn't exist in New York on 2026-03-08; it's read as EST.
    expect(
      parseDateInTimeZone(
        "2026-03-08T02:30:00",
        "America/New_York",
      ).toISOString(),
    ).toBe("2026-03-08T06:30:00.000Z");
  });
});

describe("formatInTimeZone", () => {
  it.each([
    [WINTER, "America/New_York", "2026-01-15 07:00:00 EST"],
    [SUMMER, "America/New_York", "2026-07-15 08:00:00 EDT"],
  ])("formats %s in %s with its abbreviation", (date, zone, expected) => {
    expect(formatInTimeZone(date, "yyyy-MM-dd HH:mm:ss zzz", zone)).toBe(
      expected,
    );
  });

  it("formats non-whole-hour offsets", () => {
    expect(
      formatInTimeZone(WINTER, "yyyy-MM-dd HH:mm xxx", "Asia/Kolkata"),
    ).toBe("2026-01-15 17:30 +05:30");
    expect(
      formatInTimeZone(WINTER, "yyyy-MM-dd HH:mm xxx", "Asia/Kathmandu"),
    ).toBe("2026-01-15 17:45 +05:45");
  });

  it("accepts epoch milliseconds and ISO strings", () => {
    expect(
      formatInTimeZone(WINTER.getTime(), "yyyy-MM-dd HH:mm", "Asia/Tokyo"),
    ).toBe("2026-01-15 21:00");
    expect(
      formatInTimeZone(
        "2026-01-15T12:00:00Z",
        "yyyy-MM-dd HH:mm",
        "Asia/Tokyo",
      ),
    ).toBe("2026-01-15 21:00");
  });

  it("uses the machine's zone when no zone is given", () => {
    const pad = (n: number) => String(n).padStart(2, "0");
    const expected =
      `${WINTER.getFullYear()}-${pad(WINTER.getMonth() + 1)}-` +
      `${pad(WINTER.getDate())} ${pad(WINTER.getHours())}:` +
      pad(WINTER.getMinutes());
    expect(formatInTimeZone(WINTER, "yyyy-MM-dd HH:mm")).toBe(expected);
  });

  // The scheduler preview parses each upcoming run in the schedule's zone,
  // then formats it back in that zone. It must show the original wall time.
  it.each([
    "UTC",
    "Asia/Kolkata",
    "Asia/Kathmandu",
    "America/New_York",
    "Australia/Sydney",
  ])("round-trips wall times through parseDateInTimeZone in %s", (zone) => {
    for (const wallTime of ["2026-01-15T09:00:00", "2026-07-15T09:00:00"]) {
      const parsed = parseDateInTimeZone(wallTime, zone);
      expect(formatInTimeZone(parsed, "yyyy-MM-dd'T'HH:mm:ss", zone)).toBe(
        wallTime,
      );
    }
  });
});

describe("convertToDateInTimeZone", () => {
  it("reads a zoneless string as wall time in the given zone", () => {
    expect(
      convertToDateInTimeZone(
        "2026-01-15T09:00:00",
        "Asia/Tokyo",
      ).toISOString(),
    ).toBe("2026-01-15T00:00:00.000Z");
  });
});

describe("DateAdapter", () => {
  // MUI's AdapterDateFnsV3 only works with date-fns 3. With the wrong
  // adapter/date-fns pairing these calls throw or return garbage.
  const adapter = new DateAdapter();

  it("formats and parses with date-fns 3", () => {
    const date = new Date(2026, 0, 15, 9, 30);
    expect(adapter.formatByString(date, "yyyy-MM-dd HH:mm")).toBe(
      "2026-01-15 09:30",
    );
    const parsed = adapter.parse("2026-01-15 09:30", "yyyy-MM-dd HH:mm");
    expect(parsed?.getTime()).toBe(date.getTime());
  });

  it("flags invalid input", () => {
    expect(adapter.isValid(adapter.parse("not a date", "yyyy-MM-dd"))).toBe(
      false,
    );
  });
});

describe("formatDate", () => {
  const local = new Date(2026, 0, 15, 9, 30, 0);

  it("accepts Dates, epoch milliseconds and epoch seconds", () => {
    const expected = "2026-01-15 09:30:00";
    const fmt = "yyyy-MM-dd HH:mm:ss";
    expect(formatDate(local, fmt)).toBe(expected);
    expect(formatDate(local.getTime(), fmt)).toBe(expected);
    expect(formatDate(local.getTime() / 1000, fmt)).toBe(expected);
  });

  it("returns an empty string for missing or invalid input", () => {
    expect(formatDate(null, "yyyy")).toBe("");
    expect(formatDate("not a date", "yyyy")).toBe("");
  });
});

describe("durationRenderer", () => {
  const SEC = 1000;
  const MIN = 60 * SEC;
  const HOUR = 60 * MIN;
  const DAY = 24 * HOUR;

  it.each([
    [1500, "1500ms"],
    [65_000, "1m 5s"],
    [3_725_000, "1h 2m 5s"],
    [90_061_000, "1d 1h 1m 1s"],
  ])("renders %ims as %s", (ms, expected) => {
    expect(durationRenderer(ms)).toBe(expected);
  });

  describe("millisecond range (<= 5000ms)", () => {
    it.each([
      [0, "0ms"],
      [1, "1ms"],
      [999, "999ms"],
      [1000, "1000ms"],
      [4999, "4999ms"],
      [5000, "5000ms"],
    ])("renders %ims as %s", (ms, expected) => {
      expect(durationRenderer(ms)).toBe(expected);
    });
  });

  // Every case below has at least one zero unit. When this was built on
  // date-fns' intervalToDuration, v3 started omitting zero units and they
  // rendered as "undefined" (e.g. "undefinedm 7s"). Guard against that coming
  // back if the implementation changes again.
  describe("zero-valued units", () => {
    it.each([
      // Over 5s but under a minute: minutes is zero.
      [5001, "0m 5s"],
      [7666, "0m 7s"], // real task: startTime 1796403561481, endTime 1796403569147
      [30 * SEC, "0m 30s"],
      [59 * SEC + 999, "0m 59s"],
      // Whole minutes: seconds is zero.
      [MIN, "1m 0s"],
      [5 * MIN, "5m 0s"],
      [59 * MIN, "59m 0s"],
      // Hours with zero minutes and/or seconds.
      [HOUR, "1h 0m 0s"],
      [HOUR + 5 * SEC, "1h 0m 5s"],
      [HOUR + 2 * MIN, "1h 2m 0s"],
      [23 * HOUR + 59 * MIN + 59 * SEC, "23h 59m 59s"],
      // Days with zero lower units.
      [DAY, "1d 0h 0m 0s"],
      [DAY + 7 * SEC, "1d 0h 0m 7s"],
      [DAY + 3 * MIN, "1d 0h 3m 0s"],
      [2 * DAY + 4 * HOUR, "2d 4h 0m 0s"],
    ])("renders %ims as %s", (ms, expected) => {
      expect(durationRenderer(ms)).toBe(expected);
    });

    it("renders a correct d/h/m/s breakdown for durations up to a few years", () => {
      // Walk a spread of values across every unit boundary: finely up to 3
      // days, then coarsely out to ~3 years so month- and year-length spans
      // are covered.
      const samples: number[] = [];
      for (let ms = 5001; ms < 3 * DAY; ms += 997 * SEC + 13) {
        samples.push(ms);
      }
      for (
        let ms = 3 * DAY;
        ms < 1100 * DAY;
        ms += 3 * DAY + 7 * HOUR + 13 * MIN + 17 * SEC + 19
      ) {
        samples.push(ms);
      }
      samples.push(
        6 * SEC,
        MIN - 1,
        MIN,
        MIN + 1,
        HOUR - 1,
        HOUR,
        HOUR + 1,
        DAY - 1,
        DAY,
        DAY + 1,
        // Month and year lengths, where a calendar-based implementation
        // would switch to a month or year unit.
        28 * DAY,
        29 * DAY,
        30 * DAY,
        31 * DAY,
        31 * DAY - 1,
        31 * DAY + 1,
        365 * DAY,
        366 * DAY,
        2 * 365 * DAY + DAY - 1,
      );
      const shape = /^(?:(\d+)d )?(?:(\d+)h )?(\d+)m (\d+)s$/;
      for (const ms of samples) {
        const out = durationRenderer(ms);
        const [, d = "0", h = "0", m = "NaN", sec = "NaN"] =
          out.match(shape) ?? [];
        // Including ms and out in the compared object makes a failure name the
        // exact input and output.
        expect({
          ms,
          out,
          matchesShape: shape.test(out),
          hoursInRange: Number(h) < 24,
          minutesInRange: Number(m) < 60,
          secondsInRange: Number(sec) < 60,
          // The units must add back up to the input's whole seconds.
          totalSeconds:
            ((Number(d) * 24 + Number(h)) * 60 + Number(m)) * 60 + Number(sec),
        }).toEqual({
          ms,
          out,
          matchesShape: true,
          hoursInRange: true,
          minutesInRange: true,
          secondsInRange: true,
          totalSeconds: Math.floor(ms / 1000),
        });
      }
    });
  });

  describe("unit boundaries", () => {
    it.each([
      [MIN - SEC, "0m 59s"],
      [MIN, "1m 0s"],
      [HOUR - SEC, "59m 59s"],
      [HOUR, "1h 0m 0s"],
      [DAY - SEC, "23h 59m 59s"],
      [DAY, "1d 0h 0m 0s"],
    ])("renders %ims as %s", (ms, expected) => {
      expect(durationRenderer(ms)).toBe(expected);
    });
  });

  it("truncates sub-second remainders rather than rounding", () => {
    expect(durationRenderer(65_999)).toBe("1m 5s");
    expect(durationRenderer(7999)).toBe("0m 7s");
  });

  describe("long durations", () => {
    // Days are fixed 24-hour blocks that keep counting up; there is no month
    // unit, so the output can't depend on calendar months or the timezone.
    it.each([
      [31 * DAY, "31d 0h 0m 0s"],
      [45 * DAY + 3 * HOUR, "45d 3h 0m 0s"],
      [33 * DAY + 3 * HOUR + 5 * SEC, "33d 3h 0m 5s"],
      [400 * DAY + 12 * HOUR + 34 * MIN + 56 * SEC, "400d 12h 34m 56s"],
    ])("renders %ims as %s", (ms, expected) => {
      expect(durationRenderer(ms)).toBe(expected);
    });

    it("never renders 'undefined', 'NaN' or a month unit", () => {
      for (const ms of [31 * DAY, 45 * DAY, 60 * DAY + HOUR, 200 * DAY]) {
        expect(durationRenderer(ms)).toMatch(/^\d+d \d+h \d+m \d+s$/);
      }
    });
  });

  it("is the same in every timezone and across DST", () => {
    // A 25-hour span that crosses US fall-back is still 1d 1h, not 1d 0h.
    expect(durationRenderer(25 * HOUR)).toBe("1d 1h 0m 0s");
    expect(durationRenderer(23 * HOUR)).toBe("23h 0m 0s");
  });
});

describe("formatRelativeDuration", () => {
  it("keeps millisecond precision under a second", () => {
    expect(formatRelativeDuration(1000, 1250)).toBe("250 ms ago");
    expect(formatRelativeDuration(1250, 1000)).toBe("in 250 ms");
  });

  it("uses date-fns wording, rounded down, from a second up", () => {
    expect(formatRelativeDuration(0, 119_000)).toBe("1 minute ago");
    expect(formatRelativeDuration(119_000, 0)).toBe("in 1 minute");
  });
});

describe("printableUpdatedTime", () => {
  afterEach(() => {
    vi.useRealTimers(); // restore real timers after each test
  });

  it('should return "0" if updatedTimeInMillis is null', () => {
    const result = printableUpdatedTime(null as unknown as number);
    expect(result).toBe("0 minutes ago");
  });

  it('should return "0" if updatedTimeInMillis is 0', () => {
    const result = printableUpdatedTime(0);
    expect(result).toBe("0 minutes ago");
  });

  it("should handle time difference in minutes", () => {
    vi.useFakeTimers();
    vi.setSystemTime(new Date(2024, 9, 1, 12, 0, 0)); // Set a fixed date
    const result = printableUpdatedTime(new Date(2024, 9, 1, 11, 58).getTime()); // 2 minutes ago
    expect(result).toBe("2 minutes ago");
  });

  it("should handle time difference in days", () => {
    vi.useFakeTimers();
    vi.setSystemTime(new Date(2024, 9, 10, 12, 0, 0)); // Set a fixed date
    const result = printableUpdatedTime(
      new Date(2024, 9, 5, 12, 0, 0).getTime(),
    ); // 5 days ago
    expect(result).toBe("5 days ago");
  });

  it("should handle time difference in months", () => {
    vi.useFakeTimers();
    vi.setSystemTime(new Date(2024, 9, 1, 12, 0, 0)); // Set a fixed date
    const result = printableUpdatedTime(
      new Date(2024, 6, 1, 12, 0, 0).getTime(),
    ); // 3 months ago
    expect(result).toBe("3 months ago");
  });

  it("should handle time difference in years", () => {
    vi.useFakeTimers();
    vi.setSystemTime(new Date(2024, 9, 1, 12, 0, 0)); // Set a fixed date
    const result = printableUpdatedTime(
      new Date(2022, 9, 1, 12, 0, 0).getTime(),
    ); // 2 years ago
    expect(result).toBe("about 2 years ago");
  });
});

// ---------------------------------------------------------------------------
// The tests below pin the current output of every helper in utils/date.ts and
// of the date-fns functions it re-exports. date-fns has changed defaults,
// wording and returned shapes between major versions (e.g. v3's
// intervalToDuration omitting zero units). If one of these fails after a
// date-fns or date-fns-tz upgrade, the UI output changed: decide whether that
// is intended before updating the expectation.
//
// Inputs are built with local-time constructors (new Date(y, m, d, ...)) so
// the expectations hold in any machine timezone.
// ---------------------------------------------------------------------------

const SEC = 1000;
const MIN = 60 * SEC;
const HOUR = 60 * MIN;
const DAY = 24 * HOUR;

// A fixed "now" away from any DST transition in either hemisphere.
const NOW = new Date(2026, 0, 15, 12, 0, 15, 500);

const withFixedNow = (now: Date = NOW) => {
  beforeEach(() => {
    vi.useFakeTimers();
    vi.setSystemTime(now);
  });
  afterEach(() => {
    vi.useRealTimers();
  });
};

describe("exported format constants", () => {
  it("keeps the format strings other modules depend on", () => {
    expect(DATE_FORMAT).toBe("yyyy-MM-dd HH:mm");
    expect(EXPECTED_DATE_FORMAT).toBe("yyyy-MM-dd hh:mm a");
  });
});

describe("timestampRenderer", () => {
  const local = new Date(2026, 0, 15, 9, 5, 7);

  it("formats epoch milliseconds as yyyy-MM-dd HH:mm:ss", () => {
    expect(timestampRenderer(local.getTime())).toBe("2026-01-15 09:05:07");
  });

  it("uses a 24-hour clock", () => {
    expect(timestampRenderer(new Date(2026, 0, 15, 21, 5, 7).getTime())).toBe(
      "2026-01-15 21:05:07",
    );
  });

  it("formats ISO strings", () => {
    expect(timestampRenderer("2026-01-15T09:05:07")).toBe(
      "2026-01-15 09:05:07",
    );
  });

  it.each([undefined, null, 0, "0"])(
    "returns an empty string for %s",
    (value) => {
      expect(timestampRenderer(value as unknown as number)).toBe("");
    },
  );

  // Current behavior, not necessarily desired: new Date("1768...") is an
  // Invalid Date and date-fns format() throws on it, so a numeric string or
  // garbage value crashes the caller (e.g. a data table cell). If this is
  // changed to return "", update these expectations.
  it("throws on a numeric string or an unparseable string", () => {
    expect(() => timestampRenderer(String(local.getTime()))).toThrow(
      RangeError,
    );
    expect(() => timestampRenderer("not a date")).toThrow(RangeError);
  });
});

describe("timestampRendererLocal", () => {
  it("formats as a datetime-local input value", () => {
    expect(
      timestampRendererLocal(new Date(2026, 0, 15, 21, 5, 7).getTime()),
    ).toBe("2026-01-15T21:05");
  });

  it.each([undefined, null, 0, "0", "not a date"])(
    "returns an empty string for %s",
    (value) => {
      expect(timestampRendererLocal(value as unknown as number)).toBe("");
    },
  );
});

describe("formatDateTo24Hrs", () => {
  it("formats an epoch-millisecond string on a 24-hour clock", () => {
    const ms = new Date(2026, 0, 15, 21, 5, 7).getTime();
    expect(formatDateTo24Hrs(String(ms))).toBe("2026-01-15 21:05:07");
  });

  it("throws on a non-numeric string", () => {
    expect(() => formatDateTo24Hrs("not a date")).toThrow(RangeError);
  });
});

describe("maybeFormatDate", () => {
  it.each([
    [new Date(2026, 0, 15, 9, 5), "2026-01-15 09:05 AM"],
    [new Date(2026, 0, 15, 21, 5), "2026-01-15 09:05 PM"],
    [new Date(2026, 0, 15, 0, 0), "2026-01-15 12:00 AM"],
    [new Date(2026, 0, 15, 12, 0), "2026-01-15 12:00 PM"],
  ])("formats %s on a 12-hour clock as %s", (date, expected) => {
    expect(maybeFormatDate(String(date.getTime()))).toBe(expected);
  });

  it("returns empty and non-numeric input unchanged", () => {
    expect(maybeFormatDate("")).toBe("");
    expect(maybeFormatDate("${workflow.input.date}")).toBe(
      "${workflow.input.date}",
    );
  });
});

describe("formatUnixTimeToTimeString", () => {
  it("formats epoch seconds as HH:mm:ss", () => {
    const seconds = new Date(2026, 0, 15, 21, 5, 7).getTime() / 1000;
    expect(formatUnixTimeToTimeString(seconds)).toBe("21:05:07");
  });

  it("pads midnight", () => {
    const seconds = new Date(2026, 0, 15, 0, 0, 0).getTime() / 1000;
    expect(formatUnixTimeToTimeString(seconds)).toBe("00:00:00");
  });
});

describe("formatToDateTimeString", () => {
  const local = new Date(2026, 0, 15, 9, 5, 7);
  const expected = "2026-01-15 09:05:07";

  it("accepts Dates, epoch milliseconds, epoch seconds and ISO strings", () => {
    expect(formatToDateTimeString(local)).toBe(expected);
    expect(formatToDateTimeString(local.getTime())).toBe(expected);
    expect(formatToDateTimeString(local.getTime() / 1000)).toBe(expected);
    expect(formatToDateTimeString("2026-01-15T09:05:07")).toBe(expected);
  });

  it.each([null, undefined, "", 0, "not a date", new Date("nope")])(
    "returns an empty string for %s",
    (value) => {
      expect(formatToDateTimeString(value)).toBe("");
    },
  );
});

describe("formatDate (more cases)", () => {
  it("treats numbers at or below 1e12 as epoch seconds", () => {
    // 1e12 ms is Sep 2001; anything smaller is read as seconds.
    const seconds = new Date(2026, 0, 15, 9, 30).getTime() / 1000;
    expect(formatDate(seconds, "yyyy-MM-dd HH:mm")).toBe("2026-01-15 09:30");
  });

  it("rejects impossible calendar dates in ISO strings", () => {
    expect(formatDate("2026-02-30", "yyyy-MM-dd")).toBe("");
  });

  it("throws on week-year tokens instead of silently using them", () => {
    // date-fns protects YYYY/DD because they are almost always typos for
    // yyyy/dd. If an upgrade stops throwing, these could render wrong years.
    expect(() => formatDate(new Date(2026, 0, 15), "YYYY-MM-dd")).toThrow(
      RangeError,
    );
    expect(() => formatDate(new Date(2026, 0, 15), "yyyy-MM-DD")).toThrow(
      RangeError,
    );
  });
});

describe("convertToDateObject", () => {
  it("returns valid Dates unchanged", () => {
    const date = new Date(2026, 0, 15);
    expect(convertToDateObject(date)).toBe(date);
  });

  it("parses date-only ISO strings as local midnight", () => {
    expect(convertToDateObject("2026-01-15")?.getTime()).toBe(
      new Date(2026, 0, 15).getTime(),
    );
  });

  it("parses ISO strings with a zone", () => {
    expect(convertToDateObject("2026-01-15T09:30:00Z")?.toISOString()).toBe(
      "2026-01-15T09:30:00.000Z",
    );
    expect(
      convertToDateObject("2026-01-15T09:30:00+05:30")?.toISOString(),
    ).toBe("2026-01-15T04:00:00.000Z");
  });

  it.each([null, undefined, "", "not a date", "2026-02-30", "15/01/2026"])(
    "returns null for %s",
    (value) => {
      expect(convertToDateObject(value)).toBeNull();
    },
  );

  it("returns null for an Invalid Date", () => {
    expect(convertToDateObject(new Date("nope"))).toBeNull();
  });
});

describe("dateToEpoch", () => {
  it("accepts epoch-millisecond strings", () => {
    expect(dateToEpoch("1768469400000")).toBe(1768469400000);
  });

  it("accepts ISO strings", () => {
    expect(dateToEpoch("2026-01-15T09:30:00Z")).toBe(
      Date.UTC(2026, 0, 15, 9, 30),
    );
  });

  it("returns NaN for garbage", () => {
    expect(dateToEpoch("not a date")).toBeNaN();
  });
});

describe("getStartOfDayTime / getEndOfDayTime", () => {
  it.each([
    ["a normal day", new Date(2026, 0, 15, 15, 30)],
    // DST days in the US, Europe and southern hemisphere. Whichever applies to
    // the machine's zone, the bounds must still be local midnight / 23:59:59.
    ["US spring-forward", new Date(2026, 2, 8, 15, 30)],
    ["US fall-back", new Date(2026, 10, 1, 15, 30)],
    ["EU spring-forward", new Date(2026, 2, 29, 15, 30)],
    ["AU/NZ fall-back", new Date(2026, 3, 5, 15, 30)],
  ])("returns local day bounds on %s", (_label, date) => {
    const y = date.getFullYear();
    const m = date.getMonth();
    const d = date.getDate();
    expect(getStartOfDayTime(date)).toBe(new Date(y, m, d).getTime());
    expect(getEndOfDayTime(date)).toBe(
      new Date(y, m, d, 23, 59, 59, 999).getTime(),
    );
  });

  it("returns null for missing or invalid dates", () => {
    expect(getStartOfDayTime(null)).toBeNull();
    expect(getEndOfDayTime(null)).toBeNull();
    expect(getStartOfDayTime(new Date("nope"))).toBeNull();
    expect(getEndOfDayTime(new Date("nope"))).toBeNull();
  });
});

describe("getTimeRangeTimestamps", () => {
  withFixedNow();

  it.each([
    ["15 min", 15 * MIN],
    ["15 m", 15 * MIN],
    ["1 minute", MIN],
    ["30 minutes", 30 * MIN],
    ["2 hr", 2 * HOUR],
    ["2 h", 2 * HOUR],
    ["1 hour", HOUR],
    ["12 hours", 12 * HOUR],
    ["1 day", DAY],
    ["7 days", 7 * DAY],
    ["3 d", 3 * DAY],
    ["1.5 hours", 1.5 * HOUR],
  ])("parses %s", (range, span) => {
    expect(getTimeRangeTimestamps(range)).toEqual({
      start: NOW.getTime() - span,
      end: NOW.getTime(),
    });
  });

  it("ignores case and extra whitespace", () => {
    expect(getTimeRangeTimestamps("  2   HOURS ")).toEqual({
      start: NOW.getTime() - 2 * HOUR,
      end: NOW.getTime(),
    });
  });

  it.each(["", "abc", "5", "0 days", "-1 days", "5 weeks", "1 2 3", "x hours"])(
    "falls back to the last 24 hours for %j",
    (range) => {
      expect(getTimeRangeTimestamps(range)).toEqual({
        start: NOW.getTime() - DAY,
        end: NOW.getTime(),
      });
    },
  );
});

describe("getTimeRangeTimestamps across DST", () => {
  // subDays keeps the local wall time, so across a DST change "1 day" is 23
  // or 25 hours. subHours/subMinutes are absolute. Pin both behaviors.
  const afterSpringForward = new Date(2026, 2, 9, 12, 0, 0); // US DST: Mar 8
  withFixedNow(afterSpringForward);

  it("subtracts calendar days for day units", () => {
    expect(getTimeRangeTimestamps("1 day").start).toBe(
      new Date(2026, 2, 8, 12, 0, 0).getTime(),
    );
  });

  it("subtracts absolute time for hour units", () => {
    expect(getTimeRangeTimestamps("24 hours").start).toBe(
      afterSpringForward.getTime() - DAY,
    );
  });
});

describe("getUnixTimestampHoursAgo", () => {
  it("subtracts hours from a given epoch-second timestamp", () => {
    expect(getUnixTimestampHoursAgo(2, 1_768_469_400)).toBe(
      1_768_469_400 - 2 * 3600,
    );
  });

  it("supports fractional hours", () => {
    expect(getUnixTimestampHoursAgo(0.5, 1_768_469_400)).toBe(
      1_768_469_400 - 1800,
    );
  });

  describe("without a timestamp", () => {
    withFixedNow();

    it("counts back from now and floors to whole seconds", () => {
      expect(getUnixTimestampHoursAgo(1)).toBe(
        Math.floor((NOW.getTime() - HOUR) / 1000),
      );
    });
  });
});

describe("getCurrentUnixTimestamp", () => {
  withFixedNow();

  it("returns now in whole epoch seconds", () => {
    expect(getCurrentUnixTimestamp()).toBe(Math.floor(NOW.getTime() / 1000));
  });
});

describe("startOfCurrentHour", () => {
  withFixedNow();

  it("zeroes minutes, seconds and milliseconds", () => {
    expect(startOfCurrentHour().getTime()).toBe(
      new Date(2026, 0, 15, 12, 0, 0, 0).getTime(),
    );
  });
});

describe("addMinutes / addMinutesToDate", () => {
  it.each([
    [90, new Date(2026, 0, 15, 13, 30)],
    [-30, new Date(2026, 0, 15, 11, 30)],
    [0, new Date(2026, 0, 15, 12, 0)],
  ])("adds %i minutes", (minutes, expected) => {
    const base = new Date(2026, 0, 15, 12, 0);
    expect(addMinutesToDate(base, minutes).getTime()).toBe(expected.getTime());
    expect(addMinutes(base, minutes).getTime()).toBe(expected.getTime());
  });

  it("does not mutate its input", () => {
    const base = new Date(2026, 0, 15, 12, 0);
    addMinutesToDate(base, 30);
    expect(base.getTime()).toBe(new Date(2026, 0, 15, 12, 0).getTime());
  });

  it("adds absolute time, not wall-clock time", () => {
    const base = new Date(2026, 2, 7, 12, 0);
    expect(addMinutes(base, 48 * 60).getTime() - base.getTime()).toBe(2 * DAY);
  });
});

describe("differenceInDays (re-exported from date-fns)", () => {
  it.each([
    [new Date(2026, 0, 15, 12), new Date(2026, 0, 10, 12), 5],
    [new Date(2026, 0, 10, 12), new Date(2026, 0, 15, 12), -5],
    // Partial days are truncated toward zero.
    [new Date(2026, 0, 15, 11, 59), new Date(2026, 0, 14, 12), 0],
    [new Date(2026, 0, 14, 12), new Date(2026, 0, 15, 11, 59), 0],
    [new Date(2026, 0, 16, 11, 59), new Date(2026, 0, 14, 12), 1],
  ])("differenceInDays(%s, %s) is %i", (left, right, expected) => {
    expect(differenceInDays(left, right)).toBe(expected);
  });

  it.each([
    ["US spring-forward", new Date(2026, 2, 7, 12), new Date(2026, 2, 9, 12)],
    ["US fall-back", new Date(2026, 9, 31, 12), new Date(2026, 10, 2, 12)],
    ["EU spring-forward", new Date(2026, 2, 28, 12), new Date(2026, 2, 30, 12)],
  ])(
    "counts calendar days across %s, not 24-hour blocks",
    (_label, from, to) => {
      expect(differenceInDays(to, from)).toBe(2);
    },
  );
});

describe("parse (re-exported from date-fns)", () => {
  const reference = new Date(2026, 0, 1);

  it("parses into local time", () => {
    expect(
      parse("2026-01-15 09:30", "yyyy-MM-dd HH:mm", reference).getTime(),
    ).toBe(new Date(2026, 0, 15, 9, 30).getTime());
  });

  it("parses 12-hour clock input", () => {
    expect(
      parse("2026-01-15 09:30 PM", EXPECTED_DATE_FORMAT, reference).getTime(),
    ).toBe(new Date(2026, 0, 15, 21, 30).getTime());
  });

  it("returns an Invalid Date for mismatched input", () => {
    expect(Number.isNaN(parse("nope", "yyyy-MM-dd", reference).getTime())).toBe(
      true,
    );
    expect(
      Number.isNaN(parse("2026-02-30", "yyyy-MM-dd", reference).getTime()),
    ).toBe(true);
  });

  it("throws on week-year tokens", () => {
    expect(() => parse("2026", "YYYY", reference)).toThrow(RangeError);
  });
});

describe("getDifferenceInSeconds", () => {
  it.each([
    [0, 7666, 7],
    [7666, 0, -7],
    [0, 999, 0],
    [0, 60_000, 60],
  ])("from %i to %i is %i seconds (truncated)", (from, to, expected) => {
    expect(getDifferenceInSeconds(from, to)).toBe(expected);
  });

  it("accepts ISO strings and Dates", () => {
    expect(
      getDifferenceInSeconds("2026-01-15T09:00:00Z", "2026-01-15T09:01:30Z"),
    ).toBe(90);
    expect(
      getDifferenceInSeconds(
        new Date(2026, 0, 15, 9),
        new Date(2026, 0, 15, 10),
      ),
    ).toBe(3600);
  });

  it("throws on invalid input", () => {
    expect(() => getDifferenceInSeconds("nope", 0)).toThrow(
      "Invalid date input to getDifferenceInSeconds",
    );
    expect(() => getDifferenceInSeconds(0, "nope")).toThrow();
  });
});

describe("humanizeDuration", () => {
  // These strings come straight from date-fns' en-US locale. They changed
  // wording between majors before ("about", "almost", "over"), and they are
  // shown in the UI as-is.
  const to = new Date(2026, 0, 15, 12).getTime();

  it.each([
    [0, "less than a minute"],
    [29 * SEC, "less than a minute"],
    [30 * SEC, "1 minute"],
    [89 * SEC, "1 minute"],
    [90 * SEC, "2 minutes"],
    [44 * MIN + 29 * SEC, "44 minutes"],
    [44 * MIN + 30 * SEC, "about 1 hour"],
    [90 * MIN, "about 2 hours"],
    [23 * HOUR + 59 * MIN, "about 24 hours"],
    [DAY, "1 day"],
    [41 * HOUR + 59 * MIN, "1 day"],
    [42 * HOUR, "2 days"],
    [30 * DAY, "about 1 month"],
    [45 * DAY, "about 2 months"],
    [60 * DAY, "2 months"],
    [365 * DAY, "about 1 year"],
    [700 * DAY, "almost 2 years"],
    [800 * DAY, "about 2 years"],
  ])("%ims reads %j", (ms, expected) => {
    expect(humanizeDuration(to - ms, to)).toBe(expected);
  });

  it("is direction-agnostic", () => {
    expect(humanizeDuration(to + 5 * MIN, to)).toBe("5 minutes");
  });

  it("accepts ISO strings and Dates", () => {
    expect(
      humanizeDuration("2026-01-15T09:00:00Z", "2026-01-15T09:05:00Z"),
    ).toBe("5 minutes");
    expect(humanizeDuration(new Date(to - HOUR), new Date(to))).toBe(
      "about 1 hour",
    );
  });

  it("returns an empty string for invalid input", () => {
    expect(humanizeDuration("nope", to)).toBe("");
    expect(humanizeDuration(to, "nope")).toBe("");
  });

  describe("defaulting to now", () => {
    withFixedNow();

    it("measures against the current time", () => {
      expect(humanizeDuration(NOW.getTime() - 3 * MIN)).toBe("3 minutes");
    });
  });
});

describe("formatRelativeDuration (more cases)", () => {
  const to = new Date(2026, 0, 15, 12).getTime();

  it.each([
    [0, "0 ms ago", "0 ms ago"],
    [1, "1 ms ago", "in 1 ms"],
    [999, "999 ms ago", "in 999 ms"],
    [SEC, "1 second ago", "in 1 second"],
    [59 * SEC + 999, "59 seconds ago", "in 59 seconds"],
    [MIN, "1 minute ago", "in 1 minute"],
    [119 * SEC, "1 minute ago", "in 1 minute"],
    [HOUR, "1 hour ago", "in 1 hour"],
    [2 * HOUR + 59 * MIN, "2 hours ago", "in 2 hours"],
    [DAY, "1 day ago", "in 1 day"],
    [6 * DAY, "6 days ago", "in 6 days"],
    [30 * DAY, "1 month ago", "in 1 month"],
    [45 * DAY, "1 month ago", "in 1 month"],
    [365 * DAY, "1 year ago", "in 1 year"],
    [800 * DAY, "2 years ago", "in 2 years"],
  ])("%ims reads %j / %j", (ms, past, future) => {
    expect(formatRelativeDuration(to - ms, to)).toBe(past);
    expect(formatRelativeDuration(to + ms, to)).toBe(future);
  });

  it("never rounds up", () => {
    // roundingMethod: "floor". date-fns' default is "round", which would
    // read 1m59s as "2 minutes ago".
    expect(formatRelativeDuration(to - (2 * MIN - 1), to)).toBe("1 minute ago");
  });

  it("returns an empty string for invalid input", () => {
    expect(formatRelativeDuration("nope", to)).toBe("");
    expect(formatRelativeDuration(to, "nope")).toBe("");
  });

  describe("defaulting to now", () => {
    withFixedNow();

    it("measures against the current time", () => {
      expect(formatRelativeDuration(NOW.getTime() - 3 * MIN)).toBe(
        "3 minutes ago",
      );
    });
  });
});

describe("printableUpdatedTime (more cases)", () => {
  withFixedNow();

  it.each([
    [10 * SEC, "less than a minute ago"],
    [HOUR, "about 1 hour ago"],
    [3 * HOUR, "about 3 hours ago"],
    [DAY, "1 day ago"],
    [400 * DAY, "about 1 year ago"],
  ])("%ims ago reads %j", (ms, expected) => {
    expect(printableUpdatedTime(NOW.getTime() - ms)).toBe(expected);
  });

  it("describes future times with 'in'", () => {
    expect(printableUpdatedTime(NOW.getTime() + 5 * MIN)).toBe("in 5 minutes");
  });
});

describe("getDateTime", () => {
  withFixedNow();

  const at = (
    ...args: [number, number, number, number, number, number, number?]
  ) => new Date(...args).toString();

  it.each([
    ["last", "30", "seconds", at(2026, 0, 15, 11, 59, 45, 500)],
    ["next", "30", "seconds", at(2026, 0, 15, 12, 0, 45, 500)],
    ["last", "15", "minutes", at(2026, 0, 15, 11, 45, 15, 500)],
    ["next", "15", "minutes", at(2026, 0, 15, 12, 15, 15, 500)],
    ["last", "2", "hours", at(2026, 0, 15, 10, 0, 15, 500)],
    ["next", "2", "hours", at(2026, 0, 15, 14, 0, 15, 500)],
    ["last", "3", "days", at(2026, 0, 12, 12, 0, 15, 500)],
    ["next", "3", "days", at(2026, 0, 18, 12, 0, 15, 500)],
    ["last", "1", "weeks", at(2026, 0, 8, 12, 0, 15, 500)],
    ["next", "1", "weeks", at(2026, 0, 22, 12, 0, 15, 500)],
    ["last", "2", "months", at(2025, 10, 15, 12, 0, 15, 500)],
    ["next", "2", "months", at(2026, 2, 15, 12, 0, 15, 500)],
  ])("%s %s %s", (timeframe, count, unit, expected) => {
    expect(getDateTime(timeframe, count, unit)).toBe(expected);
  });

  it("rounds to the minute when asked", () => {
    expect(getDateTime("last", "15", "minutes", true)).toBe(
      at(2026, 0, 15, 11, 45, 0, 0),
    );
  });
});

describe("commonlyUsedDateTime", () => {
  withFixedNow();
  const now = NOW.getTime();

  it.each([
    ["last15Minutes", "Last 15 Minutes", 15 * MIN],
    ["last30Minutes", "Last 30 Minutes", 30 * MIN],
    ["last1Hour", "Last 1 Hour", HOUR],
    ["last4Hours", "Last 4 Hours", 4 * HOUR],
    ["last12Hours", "Last 12 Hours", 12 * HOUR],
    ["last48Hours", "Last 48 Hours", 48 * HOUR],
    ["last72Hours", "Last 72 Hours", 72 * HOUR],
    ["lastWeek", "Last Week", 7 * DAY],
  ])("%s starts %s ago with an open end", (key, name, span) => {
    expect(commonlyUsedDateTime(key)).toEqual({
      rangeStart: String(now - span),
      rangeEnd: "",
      name,
    });
  });

  it("covers all of yesterday", () => {
    expect(commonlyUsedDateTime("yesterday")).toEqual({
      rangeStart: String(new Date(2026, 0, 14).getTime()),
      rangeEnd: String(new Date(2026, 0, 14, 23, 59, 59, 999).getTime()),
      name: "Yesterday",
    });
  });

  it("defaults to all of today", () => {
    expect(commonlyUsedDateTime("anything else")).toEqual({
      rangeStart: String(new Date(2026, 0, 15).getTime()),
      rangeEnd: String(new Date(2026, 0, 15, 23, 59, 59, 999).getTime()),
      name: "Today",
    });
  });
});

describe("getSearchDateTime", () => {
  const start = String(new Date(2026, 0, 15, 9, 5, 7).getTime());
  const end = String(new Date(2026, 1, 3, 0, 0, 0).getTime());

  it("formats a full range", () => {
    expect(getSearchDateTime(start, end)).toBe(
      "Jan 15, 2026 @ 09:05:07 - Feb 3, 2026 @ 00:00:00",
    );
  });

  it("formats an open-ended range", () => {
    expect(getSearchDateTime(start, "")).toBe("Jan 15, 2026 @ 09:05:07");
    expect(getSearchDateTime("", end)).toBe("Feb 3, 2026 @ 00:00:00");
  });
});

describe("getCombineDateTime", () => {
  it("takes the date from one timestamp and the time from the other", () => {
    const date = String(new Date(2026, 0, 15, 3, 4, 5).getTime());
    const time = String(new Date(2020, 5, 1, 21, 5, 7, 999).getTime());
    expect(getCombineDateTime(date, time)).toBe(
      String(new Date(2026, 0, 15, 21, 5, 7).getTime()),
    );
  });
});

describe("getRefreshRate", () => {
  it.each([
    ["30", "seconds", "30000"],
    ["5", "minutes", "300000"],
    ["2", "hours", "7200000"],
    ["10", "anything", "10000"],
  ])("%s %s is %s ms", (count, type, expected) => {
    expect(getRefreshRate(count, type)).toBe(expected);
  });
});

describe("convertToDateInTimeZone (more cases)", () => {
  it("passes Dates and epoch milliseconds through unchanged", () => {
    expect(convertToDateInTimeZone(WINTER, "Asia/Tokyo").getTime()).toBe(
      WINTER.getTime(),
    );
    expect(
      convertToDateInTimeZone(WINTER.getTime(), "Asia/Tokyo").getTime(),
    ).toBe(WINTER.getTime());
  });

  it("respects an explicit zone in the string", () => {
    expect(
      convertToDateInTimeZone(
        "2026-01-15T09:00:00Z",
        "Asia/Tokyo",
      ).toISOString(),
    ).toBe("2026-01-15T09:00:00.000Z");
  });

  it("handles non-whole-hour and DST zones", () => {
    expect(
      convertToDateInTimeZone(
        "2026-01-15T09:00:00",
        "Asia/Kathmandu",
      ).toISOString(),
    ).toBe("2026-01-15T03:15:00.000Z");
    expect(
      convertToDateInTimeZone(
        "2026-07-15T09:00:00",
        "America/New_York",
      ).toISOString(),
    ).toBe("2026-07-15T13:00:00.000Z");
  });
});

describe("getTimeZoneAbbreviation", () => {
  it.each([
    ["America/New_York", WINTER, "EST"],
    ["America/New_York", SUMMER, "EDT"],
    ["America/Los_Angeles", SUMMER, "PDT"],
    ["UTC", WINTER, "UTC"],
  ])("returns the abbreviation for %s", (zone, date, expected) => {
    expect(getTimeZoneAbbreviation(zone, date)).toBe(expected);
  });

  it("returns an empty string for an unknown zone", () => {
    expect(getTimeZoneAbbreviation("Not/AZone", WINTER)).toBe("");
  });
});

describe("getTimeZoneNames / guessUserTimeZone", () => {
  it("lists IANA zones", () => {
    const names = getTimeZoneNames();
    expect(names).toContain("America/New_York");
    expect(names).toContain("Europe/London");
  });

  it("guesses the zone Intl reports, falling back to UTC", () => {
    const resolved = Intl.DateTimeFormat().resolvedOptions().timeZone;
    expect(guessUserTimeZone()).toBe(resolved || "UTC");
  });
});
