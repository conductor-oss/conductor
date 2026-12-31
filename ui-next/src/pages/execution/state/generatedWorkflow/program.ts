/** Step 1: make up a program, from a seed. */

/** A statement of the made-up code. */
export type Step =
  | { kind: "call"; name: string; outcome: Outcome; skipped: number }
  | {
      kind: "loop";
      name: string;
      passes: number;
      forEach: boolean;
      silent: number;
      body: Step[];
    }
  /** A plain Java `for`: the SDK does not see it, so nothing of it is recorded. */
  | { kind: "plainFor"; times: number; body: Step[] }
  | { kind: "serverLoop"; name: string; forEach: boolean; fails: boolean[] }
  | {
      kind: "try";
      body: Step[];
      handler: Step[];
      then: "goOn" | "rethrow" | "wrap" | "save";
    }
  | { kind: "async"; name: string; lanes: Step[][]; join: "now" | "later" }
  | { kind: "joinNext" }
  | { kind: "throwSaved" }
  | { kind: "throwOwn"; tagged: boolean };
type Outcome = "completes" | "fails" | "unanswered" | "retried";

/** The same seed gives the same numbers, so the same workflow. */
export const random = (seed: number) => () => {
  seed = (seed + 0x6d2b79f5) | 0;
  let t = Math.imul(seed ^ (seed >>> 15), 1 | seed);
  t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
  return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
};

/** Makes up a program: what each call, loop and catch of it does. */
export const makeUpProgram = (r: () => number): Step[] => {
  const int = (n: number) => Math.floor(r() * n);
  let names = 0;
  const steps = (depth: number, min = 1): Step[] =>
    Array.from({ length: min + int(2) }, () => step(depth));
  const step = (depth: number): Step => {
    const name = `n${++names}`;
    const k = r();
    if (depth >= 4 || k < 0.36) {
      const o = r();
      const outcome =
        o < 0.55
          ? "completes"
          : o < 0.85
            ? "fails"
            : o < 0.93
              ? "unanswered"
              : "retried";
      return { kind: "call", name, outcome, skipped: r() < 0.5 ? 0 : 0.5 };
    }
    if (k < 0.56) {
      return {
        kind: "loop",
        name,
        passes: 1 + int(4),
        forEach: r() < 0.7,
        silent: r() < 0.5 ? 0 : 0.4,
        body: steps(depth + 1),
      };
    }
    if (k < 0.62) {
      return { kind: "plainFor", times: 2 + int(2), body: steps(depth + 1) };
    }
    if (k < 0.79) {
      const t = r();
      return {
        kind: "try",
        body: steps(depth + 1),
        handler: r() < 0.7 ? steps(depth + 1) : [],
        then:
          t < 0.45 ? "goOn" : t < 0.8 ? "rethrow" : t < 0.9 ? "wrap" : "save",
      };
    }
    if (k < 0.85) {
      return {
        kind: "serverLoop",
        name,
        forEach: r() < 0.5,
        fails: Array.from({ length: 1 + int(3) }, () => r() < 0.4),
      };
    }
    if (k < 0.93) {
      return {
        kind: "async",
        name,
        lanes: Array.from({ length: 1 + int(2) }, () => steps(depth + 1)),
        join: r() < 0.5 ? "now" : "later",
      };
    }
    if (k < 0.96) return { kind: "joinNext" };
    if (k < 0.98) return { kind: "throwSaved" };
    return { kind: "throwOwn", tagged: r() < 0.7 };
  };
  return [
    ...steps(0, 2),
    ...(r() < 0.3 ? [{ kind: "throwSaved" } as Step] : []),
  ];
};

/** The program as Java, to read when its drawing is wrong. */
export const toJava = (steps: Step[]): string => {
  const indent = (text: string) => text.replace(/^(?=.)/gm, "    ");
  const block = (body: Step[]) => `{\n${indent(toJava(body))}\n}`;
  const what = {
    completes: "",
    fails: " // may fail",
    unanswered: " // a human task that may time out",
    retried: " // fails once, and is retried",
  };
  return steps
    .map((s) => {
      switch (s.kind) {
        case "call":
          return `${s.name}();${what[s.outcome]}`;
        case "loop":
          return s.forEach
            ? `forEach("${s.name}", ${s.passes} items, item -> ${block(s.body)});`
            : `doWhile("${s.name}", () -> ${block(s.body)}, ${s.passes} times);`;
        case "plainFor":
          return `for (int i = 0; i < ${s.times}; i++) ${block(s.body)}`;
        case "serverLoop":
          return s.forEach
            ? `forEach("${s.name}", ${s.fails.length} items, step); // one task: the server runs it`
            : `repeatUntil("${s.name}", step, ${s.fails.length} times);`;
        case "try": {
          const then = {
            goOn: "",
            rethrow: "\nthrow e;",
            wrap: "\nthrow new IllegalStateException(e);",
            save: "\nsaved = e;",
          }[s.then];
          const handler = indent(`${toJava(s.handler)}${then}`.trim());
          return `try ${block(s.body)} catch (TaskFailure e) {\n${handler}\n}`;
        }
        case "async": {
          const lanes = s.lanes.map((l) => `async(() -> ${block(l)})`);
          return s.join === "now"
            ? `join(${lanes.join(", ")});`
            : lanes.map((l) => `futures.add(${l});`).join("\n");
        }
        case "joinNext":
          return "join(futures.next());";
        case "throwSaved":
          return "if (saved != null) throw saved;";
        case "throwOwn":
          return "throw new IllegalStateException();";
      }
    })
    .join("\n");
};
