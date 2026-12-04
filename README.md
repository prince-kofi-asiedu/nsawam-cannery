# Nsawam Cannery: Nightly Production Tally

## Contents

- [What this is](#what-this-is)
- [Running it](#running-it)
- [Stress results](#stress-results)
- [Design decisions](#design-decisions)
  1. [Workers return results instead of sharing state](#1-workers-return-results-instead-of-sharing-state)
  2. [`submit` and futures instead of `execute`](#2-submit-and-futures-instead-of-execute)
  3. [List the files first, then process them](#3-list-the-files-first-then-process-them)
  4. [Readers are always closed](#4-readers-are-always-closed)
  5. [Oracle's two-phase shutdown](#5-oracles-two-phase-shutdown)
  6. [Record types are an enum, checked by a switch expression](#6-record-types-are-an-enum-checked-by-a-switch-expression)
  7. [A failed file stops the run and names the file](#7-a-failed-file-stops-the-run-and-names-the-file)
  8. [Methods declare the exceptions they really throw](#8-methods-declare-the-exceptions-they-really-throw)
  9. [Held runs are `HeldRun` records, not strings](#9-held-runs-are-heldrun-records-not-strings)
  10. [Improvement: the held-run list is written to `held-runs.csv`](#10-improvement-the-held-run-list-is-written-to-held-runscsv)
  11. [The test tools are kept apart from the job](#11-the-test-tools-are-kept-apart-from-the-job)
  - [Adding rework runs safely](#adding-rework-runs-safely)
- [Diagnosis](DIAGNOSIS.md), committed before the first code change

## What this is

This is the night job that reads the day's shift logs, one file per production line per
shift, and totals the shippable cases each line produced, with quality-hold cases counted
apart. Under load, the original version gave wrong totals, crashed now and then, and leaked
file handles. [DIAGNOSIS.md](DIAGNOSIS.md) lists those defects and their causes. This README
explains how each one was fixed, and the stress results show the fixes hold.

## Running it

You need JDK 21, and Maven for the build and tests. Sample data is already in `data/`.

With Maven:

```bash
# compile both folders, run the JUnit tests and build target/nsawam-cannery.jar
mvn package
mvn test            # run the tests only

# run the job once: prints the line totals and writes the held-run list
# (defaults: reads data/, writes held-runs.csv)
java -cp target/nsawam-cannery.jar BatchTally [data-dir] [report-path]

# the test tools are not in the jar, so run them from the compiled folders.
# StressHarness runs the job many times on data/ and compares each result with
# data/EXPECTED.txt (default 200 runs on 16 threads)
java -cp target/classes:target/test-classes StressHarness
java -cp target/classes:target/test-classes StressHarness 500 8     # runs, then threads

# regenerate the sample data (optional; rewrites data/ and the expected answers)
java -cp target/classes:target/test-classes DataGenerator
```

Without Maven, `javac` builds the job and the two test tools, but not the JUnit tests:

```bash
javac -d target/classes src/main/java/*.java
javac -cp target/classes -d target/test-classes src/test/java/StressHarness.java src/test/java/DataGenerator.java
java -cp target/classes BatchTally [data-dir] [report-path]
```

On Windows, `java` separates classpath entries with `;`. Quote the classpath in
PowerShell and Git Bash, which otherwise read `;` as the end of the command. In cmd the
quotes are optional.

```powershell
java -cp "target/classes;target/test-classes" StressHarness
java -cp "target/classes;target/test-classes" StressHarness 500 8
java -cp "target/classes;target/test-classes" DataGenerator
```

With `:` on Windows, `java` fails with `Could not find or load main class StressHarness`.

`StressHarness` and `DataGenerator` always use `data/`. Only `BatchTally` takes a data folder.

The JUnit tests cover `processFile` on good, short and non-numeric lines, the held-run sort order,
`writeHeldRuns`, and the shippable total of each line against `data/EXPECTED_LINES.txt`.

`StressHarness` is the evidence for the concurrency fixes. It reports how many runs came out
wrong, how many had a worker thread crash, and how many log readers were opened and closed.
It checks only the three aggregate numbers, so the per-line totals are left to the tests.

## Stress results

Correct answer (`data/EXPECTED.txt`): 822,257 shippable cases, 73,815 held cases,
740 held runs. Per line (`data/EXPECTED_LINES.txt`): LINE_A 272,569, LINE_B 275,978,
LINE_C 273,710. "Before" is the starter code, where the harness was `BatchTally stress`; the
full output is in DIAGNOSIS.md.

| Runs, threads | Before: wrong | Before: crashed | Before: readers opened / closed | After: wrong | After: crashed | After: readers opened / closed |
|---|---|---|---|---|---|---|
| 200, 16 (default) | 200 of 200 | 37 to 53 | 30,000 / 0 | 0 of 200 | 0 | 30,000 / 30,000 |
| 500, 8 | 500 of 500 | 112 to 136 | 75,000 / 0 | 0 of 500 | 0 | 75,000 / 75,000 |
| 200, 2 | 200 of 200 | 7 to 14 | 30,000 / 0 | 0 of 200 | 0 | 30,000 / 30,000 |
| 200, 1 | 0 of 200 | 0 | 30,000 / 0 | 0 of 200 | 0 | 30,000 / 30,000 |

After: the default run and the 500-run, 8-thread run were each repeated 5 times, all with
the same result.

```text
$ java -cp target/classes:target/test-classes StressHarness
--- 200 runs on 16 threads: 0 wrong, 0 with a crashed worker, 200 correct
--- log readers opened: 30000, closed: 30000

$ java -cp target/classes:target/test-classes StressHarness 500 8
--- 500 runs on 8 threads: 0 wrong, 0 with a crashed worker, 500 correct
--- log readers opened: 75000, closed: 75000
```

# Design decisions

## 1. Workers return results instead of sharing state

**Chosen:** each file is read by `processFile`, which builds its own `FileResult`
(shippable cases per line, held cases, held runs) from local variables and returns
it. `tally` merges the results on a single thread into a `TallyResult`.

**Instead of:**
- *Locking the shared fields* (`synchronized`). This would fix the races by making
  threads take turns, which throws away the parallelism the job was built for.
- *Concurrent collections* (`ConcurrentHashMap` with `merge`, `AtomicLong`,
  `ConcurrentHashMap.newKeySet()`). I used this first, and it passed the stress
  harness. But the threads still shared mutable state, every update had to be
  written in exactly the right atomic form, and one careless `get` followed by
  `put` would bring the bug back. `tally` also still kept its results in fields,
  so two calls on the same object would overwrite each other.

**Why:** if no thread writes to anything another thread can see, the races are
impossible by design, not just avoided by careful coding. Files are still read
in parallel. Only the final merge, which takes a few microseconds, runs on one
thread. Returning a value also makes `tally` safe to call more than once on the
same object.

## 2. `submit` and futures instead of `execute`

**Chosen:** every file is handed to the pool with `submit`, and the futures are
kept. After everything is submitted, a second loop calls `get` on each future.

**Why:** with `execute`, an exception killed the worker thread, `tally` never
found out, and it reported partial totals as if they were complete. `get`
rethrows a worker's exception, so a failed file stops the run instead of quietly
shrinking the totals. Submitting first and calling `get` afterwards keeps the
files running in parallel. Calling `get` straight after each `submit` would make
them run one at a time.

## 3. List the files first, then process them

**Chosen:** `listData` collects the log paths, then `tally` submits them.

**Instead of:** reading the directory inside `tally` and submitting each file
as soon as it is found.

**Why:** if listing the folder fails, it fails before any worker has started, so
nothing is left half-done. "Find the inputs" can also be tested on its own.
Streaming the files in would save almost nothing: listing takes about 0.13 ms
against roughly 22 ms for a whole run. I removed the sort in `listData`: every
result is a sum, a count or a set, so file order never mattered.

## 4. Readers are always closed

**Chosen:** `processFile` opens each log in a try-with-resources header, and
`openLog` uses `Files.newBufferedReader(f)` instead of `FileReader`.

**Why:** try-with-resources closes the reader on every exit path, including when
a line fails to parse, which is what caused the "too many open files" problem.
The opened and closed counters stay in `openLog`, so the stress harness can show
the leak is gone (readers opened equals readers closed). The NIO reader also
fails on bytes it cannot decode, where `FileReader` silently replaced them, so a
damaged log is noticed instead of being counted under a garbled line name.

## 5. Oracle's two-phase shutdown

**Chosen:** `shutdownAndAwaitTermination` follows the pattern in Oracle's
`ExecutorService` documentation. It calls `shutdown`, waits, calls `shutdownNow`
if tasks are still running, and on interruption calls `shutdownNow` and restores
the thread's interrupt flag. It runs in a `finally` block.

**Why:** the original ignored the result of `awaitTermination`. On a slow night
it could have read the totals while workers were still writing them. Running in
`finally` means the pool is shut down even when a worker fails.

## 6. Record types are an enum, checked by a switch expression

**Chosen:** a `RecordType` enum (`STANDARD`, `QUALITY_HOLD`). Each line's type is
parsed with `RecordType.valueOf`, and `processFile` handles it in a `switch`
expression with no `default` branch.

**Why:** the original compared raw strings, so an unknown or misspelt type
matched neither check and its cases vanished without an error. Now:
- An unknown type in a log fails at `valueOf`, loudly, when the line is read.
- A switch *expression* must cover every enum value, or the code won't compile.
  An `if` / `else if`, or a plain `switch` statement, would compile with a
  value missing and silently skip it.

`DataGenerator` still writes the type names as plain text, on purpose. The test data
stays independent of the code that reads it, so if the two ever drift apart the
parser catches it, and bad types can still be written into test data on purpose.

## 7. A failed file stops the run and names the file

**Chosen:** when `get` throws `ExecutionException`, `tally` calls `shutdownNow` so
no more files start, then unwraps the cause with a pattern `switch`:
- `IOException` is rethrown as an `IOException` with the file path.
- `RuntimeException` (a bad line, for example) becomes an `IllegalStateException`
  with the file path.
- `Error` (such as `OutOfMemoryError`) is rethrown unchanged.
- Any other exception becomes an `IllegalStateException` with the file path. None
  can occur today, because `processFile` throws only `IOException`, but the
  `switch` must cover every case to compile.

`processFile` no longer catches read errors itself.

**Instead of:** printing the error and skipping the file, as the original did, or
letting the `ExecutionException` through as it is.

**Why:** a skipped file gave a short total that looked complete. An
`ExecutionException` hides which file failed, and the path is the first thing
whoever fixes it needs. Keeping I/O failures as `IOException` lets a caller tell
"fix the file and rerun" apart from "bug in the code". An `Error` means the JVM
itself is in trouble, so it is not ours to wrap. Once one file fails, the night's
totals are void, so there is no point reading the rest.

## 8. Methods declare the exceptions they really throw

**Chosen:** `main`, `tally`, `runOnce` and `StressHarness.main` declare
`IOException, InterruptedException` instead of `throws Exception`.

**Why:** the signature now tells the caller what can go wrong, and the compiler
checks it. `InterruptedException` stays visible, so a request to stop reaches the
caller instead of disappearing into a catch-all.

## 9. Held runs are `HeldRun` records, not strings

**Chosen:** `record HeldRun(String line, RunId runId, long cases)`, collected in
a `Set`. `RunId.parse` reads the shift and run numbers out of the ID text
(`<line>-S<shift>-<run>`) once, when the log line is read.

**Instead of:** the formatted text `"Held: <cases> cases on <line>, run <runId>"`,
or a plain `String` run ID split apart each time the report is sorted.

**Why:** the data stays data until it is written out. Records compare by their
fields, so the set removes duplicates exactly as the strings did (the stress
harness still counts 740). The report can sort by shift and run as numbers, so
shift 2 comes before shift 10, which sorting the text gets wrong. Parsing once
means a run ID in the wrong format fails its file while it is read, with the
file named (decision 7), not later in the middle of the sort.

## 10. Improvement: the held-run list is written to `held-runs.csv`

**Chosen:** the report goes to `held-runs.csv` unless a `report-path` argument
names another file. `runOnce` deletes the old report before the tally starts.
After a good tally, `writeHeldRuns` writes the list, sorted by
`HeldRun.SHIFT_ORDER`, to a temp file in the same folder and moves it into place
with `ATOMIC_MOVE`. A report path with no parent folder is rejected with an
`IllegalArgumentException` before the temp file is created.

**Why:** the morning shift needs the held runs as a file they can open, not as
console output. The atomic move means nobody ever opens a half-written list.
Deleting first means a failed night leaves no list at all, rather than
yesterday's list looking like today's. The temp file sits in the same folder
because an atomic move cannot cross drives, and `finally` removes it if the
write fails.

## 11. The test tools are kept apart from the job

**Chosen:** `BatchTally` holds only the nightly job. It takes an optional data
folder and report path (`BatchTally [data-dir] [report-path]`), and its thread
count is the constant `THREADS`. `StressHarness` and `DataGenerator` have their
own `main` methods in `src/test/java`.

**Instead of:** `generate` and `stress` subcommands on `BatchTally`.

**Why:** the shipped job no longer carries test code, and Maven leaves
`src/test/java` out of the jar. The reader counters stay in `openLog`, because
they are the only way the harness can show every reader is closed (decision 4).
Moving them out would mean adding a hook to the job, which is more code than the
two counters.

## Adding rework runs safely

1. Add `REWORK` to `RecordType`.
2. Compile. The build fails at the `switch` in `processFile` with "the switch
   expression does not cover all possible input values". Nothing can ship until
   rework has its own counting rule.
3. Add `case REWORK -> { ... }` with the rule the plant specifies. If rework
   needs its own total, add a field to `FileResult` and `TallyResult`. The
   compiler then flags every place that builds them, so the merge in `tally`
   can't be missed either.

Before this change, adding rework would have compiled and run, and every rework
case would have been silently left out of the report.
