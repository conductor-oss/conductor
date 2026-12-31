/** Stage 1: make up the code of a workflow. */

/** A statement of the code. */
export type Statement =
  /** Calls one task. */
  | { kind: "call"; name: string; outcome: Outcome; chanceToSkip: number }
  /** A `forEach` or a `doWhile` whose body is code: what this test is about. */
  | {
      kind: "loop";
      name: string;
      forEach: boolean;
      /** The most items of a `forEach`, or passes of a `doWhile`: each run of it can have fewer. */
      passes: number;
      /** How likely a pass is to return at once, with no task called. */
      chanceOfEmptyPass: number;
      body: Statement[];
    }
  /** A plain Java `for`: the SDK does not see it, so nothing of it is recorded. */
  | { kind: "plainFor"; times: number; body: Statement[] }
  /** A loop of one task call: the server runs it, and has a task for it. */
  | { kind: "serverLoop"; name: string; forEach: boolean; fails: boolean[] }
  /** `switchOn`: takes the case that has `body`. */
  | { kind: "switch"; name: string; body: Statement[] }
  | {
      kind: "try";
      body: Statement[];
      catches: "TaskFailure" | "Exception";
      handler: Statement[];
      then: "goOn" | "rethrow" | "wrap" | "save";
    }
  /** Starts branches that run at the same time, and joins them at once, later or never. */
  | { kind: "async"; branches: Statement[][]; join: "now" | "later" }
  | { kind: "joinNext" }
  | { kind: "throwSaved" }
  /** Throws an exception that is not a task's failure. */
  | { kind: "throwOwn"; inOverloadedMethod: boolean };

type Outcome =
  | "completes"
  | "may fail"
  | "a human task that may time out"
  | "fails once, and is retried"
  /** An event, or a workflow it starts: the code goes on at once, also when it fails. */
  | "not waited for";

/** How likely each kind of statement is. */
const WEIGHTS: Record<Statement["kind"], number> = {
  call: 36,
  loop: 24,
  try: 15,
  async: 8,
  plainFor: 8,
  serverLoop: 5,
  switch: 4,
  joinNext: 2,
  throwSaved: 2,
  throwOwn: 2,
};
const OUTCOMES: Record<Outcome, number> = {
  completes: 48,
  "may fail": 30,
  "a human task that may time out": 7,
  "fails once, and is retried": 7,
  "not waited for": 8,
};
const DEEPEST = 4;

/** The same seed gives the same numbers, so the same workflow, on every computer. */
export const random = (seed: number) => () => {
  seed = (seed + 0x6d2b79f5) | 0;
  let t = Math.imul(seed ^ (seed >>> 15), 1 | seed);
  t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
  return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
};

/** Makes up a program. It always has a loop. */
export const makeUpProgram = (r: () => number): Statement[] => {
  const chance = (p: number) => r() < p;
  const upTo = (n: number) => 1 + Math.floor(r() * n);
  const pick = <T extends string>(weights: Record<T, number>): T => {
    const all = Object.entries(weights) as [T, number][];
    let at = r() * all.reduce((sum, [, weight]) => sum + weight, 0);
    return (all.find(([, weight]) => (at -= weight) < 0) ?? all[0])[0];
  };

  let names = 0;
  const statements = (depth: number): Statement[] =>
    Array.from({ length: upTo(2) }, () => statement(depth, pick(WEIGHTS)));

  const statement = (depth: number, kind: Statement["kind"]): Statement => {
    const name = `n${++names}`;
    switch (depth < DEEPEST ? kind : "call") {
      case "call":
        return {
          kind: "call",
          name,
          outcome: pick(OUTCOMES),
          chanceToSkip: chance(0.5) ? 0 : 0.5,
        };
      case "loop":
        return {
          kind: "loop",
          name,
          forEach: chance(0.7),
          passes: upTo(4),
          chanceOfEmptyPass: chance(0.5) ? 0 : 0.4,
          body: statements(depth + 1),
        };
      case "plainFor":
        return {
          kind: "plainFor",
          times: 1 + upTo(2),
          // most often around a loop, so that a loop has several runs in a row
          body: chance(0.3)
            ? statements(depth + 1)
            : [statement(depth + 1, chance(0.5) ? "try" : "loop")],
        };
      case "serverLoop":
        return {
          kind: "serverLoop",
          name,
          forEach: chance(0.5),
          fails: Array.from({ length: upTo(3) }, () => chance(0.4)),
        };
      case "switch":
        return { kind: "switch", name, body: statements(depth + 1) };
      case "try": {
        const then = pick({ goOn: 45, rethrow: 35, wrap: 10, save: 10 });
        return {
          kind: "try",
          body: chance(0.6)
            ? statements(depth + 1)
            : [statement(depth + 1, "loop")],
          catches: then !== "save" && chance(0.4) ? "Exception" : "TaskFailure",
          handler: chance(0.7) ? statements(depth + 1) : [],
          then,
        };
      }
      case "async":
        return {
          kind: "async",
          branches: Array.from({ length: upTo(2) }, () =>
            statements(depth + 1),
          ),
          join: chance(0.5) ? "now" : "later",
        };
      case "throwOwn":
        return { kind: "throwOwn", inOverloadedMethod: chance(0.3) };
      case "joinNext":
        return { kind: "joinNext" };
      case "throwSaved":
        return { kind: "throwSaved" };
    }
  };

  return [
    ...(chance(0.4) ? statements(0) : []),
    statement(0, chance(0.6) ? "loop" : "try"),
    statement(0, "loop"),
    ...(chance(0.5) ? statements(0) : []),
    ...(chance(0.3) ? [{ kind: "throwSaved" } as const] : []),
  ];
};

/** The program as Java, to read when its drawing is wrong. */
export const toJava = (statements: Statement[]): string => {
  const block = (lines: string[]) => {
    const text = lines.filter((line) => line !== "").join("\n");
    return text === "" ? "{ }" : `{\n${text.replace(/^(?=.)/gm, "    ")}\n}`;
  };
  const java = (s: Statement): string => {
    switch (s.kind) {
      case "call": {
        const call = `${s.name}();`;
        return `${s.chanceToSkip > 0 ? `if (sometimes()) ${call}` : call}${
          s.outcome === "completes" ? "" : ` // ${s.outcome}`
        }`;
      }
      case "loop": {
        const body = block([
          s.chanceOfEmptyPass > 0 ? "if (sometimes()) return;" : "",
          toJava(s.body),
        ]);
        return s.forEach
          ? `forEach("${s.name}", up to ${s.passes} items, item -> ${body});`
          : `doWhile("${s.name}", () -> ${body}, up to ${s.passes} times);`;
      }
      case "plainFor":
        return `for (int i = 0; i < ${s.times}; i++) ${block([toJava(s.body)])}`;
      case "serverLoop":
        return s.forEach
          ? `forEach("${s.name}", ${s.fails.length} items, task); // the server runs it`
          : `repeatUntil("${s.name}", task, ${s.fails.length} times); // the server runs it`;
      case "switch":
        return `switchOn("${s.name}", "a").when("a", () -> ${block([toJava(s.body)])}).otherwise(() -> other()).run();`;
      case "try": {
        const then = {
          goOn: "",
          rethrow: "throw e;",
          wrap: "throw new IllegalStateException(e);",
          save: "saved = e;",
        }[s.then];
        return `try ${block([toJava(s.body)])} catch (${s.catches} e) ${block([toJava(s.handler), then])}`;
      }
      case "async": {
        const branches = s.branches.map(
          (branch) => `async(() -> ${block([toJava(branch)])})`,
        );
        return s.join === "now"
          ? `join(${branches.join(", ")});`
          : branches.map((branch) => `futures.add(${branch});`).join("\n");
      }
      case "joinNext":
        return "join(futures.next());";
      case "throwSaved":
        return "if (saved != null) throw saved;";
      case "throwOwn":
        return `throw new IllegalStateException();${
          s.inOverloadedMethod ? " // in an overloaded method" : ""
        }`;
    }
  };
  return statements.map(java).join("\n");
};
