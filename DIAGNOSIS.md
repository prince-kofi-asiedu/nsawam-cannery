# DIAGNOSIS: Nsawam Cannery nightly tally (`BatchTally`)

The nightly tally gives wrong totals, crashes and leaks files when it runs on many threads.
This document lists each defect, ranked by how much harm it can do to the business. For each
one it gives the cause, why it matters, when it happens and the business risk.
It then links the plant's reported symptoms to the defects, explains why the failures are
intermittent, names the most dangerous defect, and ends with the test results.

**Terms used**

- **Worker thread:** one of the threads that read log files at the same time.
- **Under load:** many threads running at once. Some defects only show up then.
- **Stress run:** `BatchTally stress`, which runs the job many times and compares each result
  with the known correct answer.
- **Intermittent:** happens on some runs but not others. **Deterministic:** happens the same
  way every time. **Latent:** possible, but not seen in testing yet.

## Observations from the stress harness

- **Intermittent, and only under load:** wrong totals, wrong held-case counts, missing
  warnings and crashed worker threads (defects 1, 3 and 5). On 1 thread every run was correct.
  On 16 threads all 200 runs were wrong on every try, and the wrong numbers changed every time.
- **Deterministic:** the job never notices a crashed worker and still reports success
  (defect 2), and no log file is ever closed: 0 readers closed in every run (defect 4).
- **Not seen yet, but possible:** a slow night, bad or damaged log lines, or two calls sharing
  one object (defects 6 to 9).

## Defects

| Rank | Defect | Where | Cause | Why it matters | When it happens | Business risk |
|---|---|---|---|---|---|---|
| 1 | Shared `warnings` list breaks and crashes workers | `addWarning`, `warnings` field | All threads add to one `ArrayList`, which is not safe to share. One thread reads the list while another changes it, so Java throws `ConcurrentModificationException`. Two adds at once can also lose a warning or damage the list. | Held runs go missing from the list the morning shift uses. Each crash also stops that worker's file halfway (defect 2). | Intermittent, under load only. No crashes on 1 thread. | Held stock may be shipped by mistake: a food-safety and recall risk. |
| 2 | The job does not notice when a worker fails | `tally` (`pool.execute`) and the `catch` in `processFile` | Tasks are started with `execute`, so a crash just kills the thread. Java prints the error, but `tally` never finds out and adds up whatever finished. An unreadable file is printed and skipped. | The job prints a total and exits successfully even after losing data, so nobody knows to run it again. | Every failure goes unnoticed. Failures mostly come from defect 1. | Decisions are made on incomplete numbers. |
| 3 | Shippable totals lose updates | `processFile`: `totals.put(...)` | All threads update one `HashMap` with no lock. Two threads can read the same old value, so one update is lost. `final` does not make the map safe to share. | Totals come out too low with no warning. | Intermittent, under load only. 0 of 200 runs wrong on 1 thread; 200 of 200 wrong on 16. | Wrong figures for dispatch, invoicing and planning, different each night. |
| 4 | Log files are never closed | `processFile`: `openLog(f)` | The reader is opened but never closed: no `close()` and no try-with-resources. | Each open file holds a system file handle until Java's garbage collector happens to free it. | Deterministic: every file, every run, any thread count. | With more files or longer runs, "Too many open files" errors skip files or stop the job. |
| 5 | Held-case count loses updates | `processFile`: `heldCases = heldCases + value` | Same problem as defect 3, on a shared number. | The held-case total comes out low. | Intermittent, under load only. Rarer than defect 3. | Held stock is under-counted. |
| 6 | `tally` keeps its results in shared fields | `tally` and the fields `totals`, `heldCases`, `warnings` | `tally` clears the object's fields, lets workers write into them and returns only the grand total. It never builds its own result. | Two calls on the same object overwrite each other. This design is also why defects 1, 3 and 5 exist. | Latent: today each object is used once. | Any reuse (retry, scheduler, second report) gives wrong results with no error. |
| 7 | Shutdown skips steps Oracle recommends | `tally`: `shutdown()` and `awaitTermination(...)` | Oracle recommends: shut down, check whether the wait timed out, force-stop (`shutdownNow`) if so, and handle interruption. `tally` only does the first step and ignores the timeout result. | After a timeout, the job reads totals while workers are still writing them, and leftover workers keep running. | Latent: only on a slow night. | Partial totals on the busiest nights. |
| 8 | Record types are plain strings, not an enum, so unknown types are dropped and the job carries on | `processFile`: `type.equals("STANDARD")` and `"QUALITY_HOLD"` | Nothing defines the valid types, so an unknown type matches neither check and is skipped without a message. The job keeps running and still reports success. An enum would reject it when the line is read, and a `switch` over it would not compile until every type is handled. A broken line throws an uncaught error that kills the worker. | Cases can vanish without any error. Adding a new type means finding every string by hand. | Deterministic, given bad input. | A new type (for example, rework) or one corrupt line drops cases silently. |
| 9 | Invalid characters in a log file are silently changed | `openLog`: `new FileReader(f.toFile())` | `FileReader` replaces any bytes it cannot decode with a placeholder character (`?`) instead of reporting an error. Using `Files.newBufferedReader(f, StandardCharsets.UTF_8)` instead would throw `MalformedInputException` (an `IOException`), so the bad file is noticed. | A damaged file is read as if it were fine, so its cases can be counted under a wrong line name. | Deterministic, given a damaged file. | Per-line totals can be wrong, and a damaged log goes unnoticed. |
| 10 | Exception handling is too broad | `main`, `tally`, `runOnce`, `stress` (`throws Exception`); `processFile` (`catch (IOException)`) | Four methods declare the catch-all `throws Exception` instead of the real exceptions. Every read error (missing file, no permission, bad encoding) gets the same treatment: print and skip. | Callers cannot tell which failures are worth retrying, and an interruption is never handled properly. | Deterministic: whenever an error occurs. | Low on its own, but it adds to defect 2: a skipped file still ends in "success". |

## What the plant saw, and which defect causes it

| What the plant manager reported | Cause |
|---|---|
| Line totals off by a few cases, never the same way twice | Defects 3 and 5: threads overwrite each other's updates. Defect 1: crashed workers skip the rest of their file. |
| The job crashes now and then | Defect 1: the shared `warnings` list throws errors when two threads use it at once. Defect 2: the job does not notice. |
| "Too many open files" after it has run for a while, then the job grinds to a halt | Defect 4: no log file is ever closed. Java only frees leaked files when its garbage collector happens to run, so on a busy server they pile up over time until the system limit is reached. |
| Past changes quietly broke the counting, and rework runs are coming | Defect 8: record types are plain strings, so a new type that is missed in one place is dropped without any error. |

## Why the failures are intermittent and only show up under load

Defects 1, 3 and 5 are race conditions. Each update is really three steps: read the current
value, change it, write it back. If two threads do those steps on the same field at the same
moment, one thread's write overwrites the other's, or one thread sees the list half-changed and
throws an error.

Whether that overlap happens depends on timing: exactly when the operating system pauses and
resumes each thread. That timing is different on every run, so the same input gives a different
wrong answer each time. One thread never overlaps with another, so it is always right. With two
or more threads every run went wrong, and more threads meant more crashed workers:

| Threads | Runs wrong | Runs with a crashed worker |
|---|---|---|
| 1 | 0 of 200 (no overlap is possible) | 0 |
| 2 | 200 of 200 | 7 to 14 |
| 16 | 200 of 200 | 37 to 53 |

The file leak (defect 4) is the opposite. It happens on every run, but its effect is delayed:
the error only appears once enough unclosed files have built up.

## Most dangerous defect

**Defect 1, the shared `warnings` list.**

1. **It is a safety risk, not just a money risk.** The list tells the morning shift which runs
   are on quality hold. In one run it had only 19 of 740 warnings, so held food stock could
   be shipped.
2. **It is where the crashes come from.** Every error printed in a normal run points to
   `addWarning`. Each crash also stops a file halfway, causing the biggest errors (up to 637,051 cases missing in one run) and
   leaving files open (defect 4).
3. **Nobody is told.** Because of defect 2, the job still reports success, so an incomplete
   list looks just as trustworthy as a correct one.

## Test results (before any fix)

Run on the unchanged starter code with the sample data. Correct answer (`data/EXPECTED.txt`):
**822,257** shippable cases, **73,815** held cases, **740** warnings. (Stress mode prints the
warning count as "held-run notes".)

`stress` (200 runs, 16 threads), 5 tries:

| Try | Wrong | With a crashed worker | Correct | Readers opened | Readers closed |
|---|---|---|---|---|---|
| 1 | 200 | 51 | 0 | 30,000 | 0 |
| 2 | 200 | 37 | 0 | 30,000 | 0 |
| 3 | 200 | 53 | 0 | 30,000 | 0 |
| 4 | 200 | 53 | 0 | 30,000 | 0 |
| 5 | 200 | 52 | 0 | 30,000 | 0 |

Raw output:

```text
$ java -cp target/classes BatchTally stress   # try 1
run 0: grand 488967 (expected 822257), held cases 49961 (expected 73815), held-run notes 401 (expected 740), a worker thread crashed
run 1: grand 718867 (expected 822257), held cases 68757 (expected 73815), held-run notes 531 (expected 740), a worker thread crashed
run 2: grand 696932 (expected 822257), held cases 73560 (expected 73815), held-run notes 602 (expected 740)
run 3: grand 783065 (expected 822257), held cases 73520 (expected 73815), held-run notes 616 (expected 740)
run 4: grand 709161 (expected 822257), held cases 68079 (expected 73815), held-run notes 551 (expected 740), a worker thread crashed
run 5: grand 692851 (expected 822257), held cases 62892 (expected 73815), held-run notes 456 (expected 740), a worker thread crashed
run 6: grand 790210 (expected 822257), held cases 73815 (expected 73815), held-run notes 572 (expected 740)
run 7: grand 771921 (expected 822257), held cases 73815 (expected 73815), held-run notes 298 (expected 740)
run 8: grand 802189 (expected 822257), held cases 73815 (expected 73815), held-run notes 440 (expected 740)
run 9: grand 806213 (expected 822257), held cases 73815 (expected 73815), held-run notes 653 (expected 740)
--- 200 runs on 16 threads: 200 wrong, 51 with a crashed worker, 0 correct
--- log readers opened: 30000, closed: 0

$ java -cp target/classes BatchTally stress   # try 2
run 0: grand 498142 (expected 822257), held cases 48048 (expected 73815), held-run notes 386 (expected 740), a worker thread crashed
run 1: grand 726585 (expected 822257), held cases 67588 (expected 73815), held-run notes 603 (expected 740), a worker thread crashed
run 2: grand 791630 (expected 822257), held cases 73650 (expected 73815), held-run notes 298 (expected 740)
run 3: grand 632806 (expected 822257), held cases 58139 (expected 73815), held-run notes 417 (expected 740), a worker thread crashed
run 4: grand 791225 (expected 822257), held cases 73815 (expected 73815), held-run notes 624 (expected 740)
run 5: grand 781420 (expected 822257), held cases 73815 (expected 73815), held-run notes 618 (expected 740)
run 6: grand 790493 (expected 822257), held cases 73815 (expected 73815), held-run notes 637 (expected 740)
run 7: grand 799878 (expected 822257), held cases 73815 (expected 73815), held-run notes 660 (expected 740)
run 8: grand 798072 (expected 822257), held cases 73815 (expected 73815), held-run notes 537 (expected 740)
run 9: grand 299286 (expected 822257), held cases 30040 (expected 73815), held-run notes 165 (expected 740), a worker thread crashed
--- 200 runs on 16 threads: 200 wrong, 37 with a crashed worker, 0 correct
--- log readers opened: 30000, closed: 0

$ java -cp target/classes BatchTally stress   # try 3
run 0: grand 468746 (expected 822257), held cases 50042 (expected 73815), held-run notes 411 (expected 740), a worker thread crashed
run 1: grand 713734 (expected 822257), held cases 69999 (expected 73815), held-run notes 525 (expected 740), a worker thread crashed
run 2: grand 798019 (expected 822257), held cases 73739 (expected 73815), held-run notes 548 (expected 740)
run 3: grand 391986 (expected 822257), held cases 36963 (expected 73815), held-run notes 246 (expected 740), a worker thread crashed
run 4: grand 792255 (expected 822257), held cases 73815 (expected 73815), held-run notes 585 (expected 740)
run 5: grand 793391 (expected 822257), held cases 73815 (expected 73815), held-run notes 620 (expected 740)
run 6: grand 790748 (expected 822257), held cases 73815 (expected 73815), held-run notes 394 (expected 740)
run 7: grand 790192 (expected 822257), held cases 73815 (expected 73815), held-run notes 571 (expected 740)
run 8: grand 523201 (expected 822257), held cases 48088 (expected 73815), held-run notes 368 (expected 740), a worker thread crashed
run 9: grand 262519 (expected 822257), held cases 24396 (expected 73815), held-run notes 111 (expected 740), a worker thread crashed
--- 200 runs on 16 threads: 200 wrong, 53 with a crashed worker, 0 correct
--- log readers opened: 30000, closed: 0

$ java -cp target/classes BatchTally stress   # try 4
run 0: grand 461128 (expected 822257), held cases 45925 (expected 73815), held-run notes 373 (expected 740), a worker thread crashed
run 1: grand 685761 (expected 822257), held cases 64296 (expected 73815), held-run notes 551 (expected 740), a worker thread crashed
run 2: grand 588281 (expected 822257), held cases 55715 (expected 73815), held-run notes 462 (expected 740), a worker thread crashed
run 3: grand 786622 (expected 822257), held cases 73656 (expected 73815), held-run notes 525 (expected 740)
run 4: grand 786982 (expected 822257), held cases 73815 (expected 73815), held-run notes 532 (expected 740)
run 5: grand 779003 (expected 822257), held cases 73695 (expected 73815), held-run notes 582 (expected 740)
run 6: grand 799861 (expected 822257), held cases 73815 (expected 73815), held-run notes 635 (expected 740)
run 7: grand 667902 (expected 822257), held cases 66246 (expected 73815), held-run notes 551 (expected 740), a worker thread crashed
run 8: grand 791625 (expected 822257), held cases 73815 (expected 73815), held-run notes 583 (expected 740)
run 9: grand 789666 (expected 822257), held cases 73815 (expected 73815), held-run notes 601 (expected 740)
--- 200 runs on 16 threads: 200 wrong, 53 with a crashed worker, 0 correct
--- log readers opened: 30000, closed: 0

$ java -cp target/classes BatchTally stress   # try 5
run 0: grand 430251 (expected 822257), held cases 45937 (expected 73815), held-run notes 360 (expected 740), a worker thread crashed
run 1: grand 556157 (expected 822257), held cases 50157 (expected 73815), held-run notes 424 (expected 740), a worker thread crashed
run 2: grand 650213 (expected 822257), held cases 60058 (expected 73815), held-run notes 524 (expected 740), a worker thread crashed
run 3: grand 715710 (expected 822257), held cases 73692 (expected 73815), held-run notes 580 (expected 740)
run 4: grand 784460 (expected 822257), held cases 73734 (expected 73815), held-run notes 556 (expected 740)
run 5: grand 215974 (expected 822257), held cases 19775 (expected 73815), held-run notes 51 (expected 740), a worker thread crashed
run 6: grand 185206 (expected 822257), held cases 16971 (expected 73815), held-run notes 19 (expected 740), a worker thread crashed
run 7: grand 802556 (expected 822257), held cases 73815 (expected 73815), held-run notes 638 (expected 740)
run 8: grand 788531 (expected 822257), held cases 72862 (expected 73815), held-run notes 573 (expected 740), a worker thread crashed
run 9: grand 564379 (expected 822257), held cases 51831 (expected 73815), held-run notes 368 (expected 740), a worker thread crashed
--- 200 runs on 16 threads: 200 wrong, 52 with a crashed worker, 0 correct
--- log readers opened: 30000, closed: 0
```

`stress 500 8` (500 runs, 8 threads), 5 tries:

| Try | Wrong | With a crashed worker | Correct | Readers opened | Readers closed |
|---|---|---|---|---|---|
| 1 | 500 | 112 | 0 | 75,000 | 0 |
| 2 | 500 | 136 | 0 | 75,000 | 0 |
| 3 | 500 | 119 | 0 | 75,000 | 0 |
| 4 | 500 | 131 | 0 | 75,000 | 0 |
| 5 | 500 | 131 | 0 | 75,000 | 0 |

Raw output:

```text
$ java -cp target/classes BatchTally stress 500 8   # try 1
run 0: grand 430354 (expected 822257), held cases 43948 (expected 73815), held-run notes 332 (expected 740), a worker thread crashed
run 1: grand 643760 (expected 822257), held cases 59259 (expected 73815), held-run notes 537 (expected 740), a worker thread crashed
run 2: grand 794787 (expected 822257), held cases 73815 (expected 73815), held-run notes 653 (expected 740)
run 3: grand 720259 (expected 822257), held cases 70124 (expected 73815), held-run notes 574 (expected 740), a worker thread crashed
run 4: grand 734062 (expected 822257), held cases 67332 (expected 73815), held-run notes 543 (expected 740), a worker thread crashed
run 5: grand 778253 (expected 822257), held cases 73545 (expected 73815), held-run notes 542 (expected 740), a worker thread crashed
run 6: grand 792536 (expected 822257), held cases 73698 (expected 73815), held-run notes 566 (expected 740)
run 7: grand 794211 (expected 822257), held cases 73673 (expected 73815), held-run notes 596 (expected 740)
run 8: grand 776854 (expected 822257), held cases 73598 (expected 73815), held-run notes 550 (expected 740)
run 9: grand 734260 (expected 822257), held cases 73815 (expected 73815), held-run notes 246 (expected 740)
--- 500 runs on 8 threads: 500 wrong, 112 with a crashed worker, 0 correct
--- log readers opened: 75000, closed: 0

$ java -cp target/classes BatchTally stress 500 8   # try 2
run 0: grand 446238 (expected 822257), held cases 46401 (expected 73815), held-run notes 365 (expected 740), a worker thread crashed
run 1: grand 560825 (expected 822257), held cases 68463 (expected 73815), held-run notes 596 (expected 740), a worker thread crashed
run 2: grand 389228 (expected 822257), held cases 36304 (expected 73815), held-run notes 246 (expected 740), a worker thread crashed
run 3: grand 789377 (expected 822257), held cases 73815 (expected 73815), held-run notes 565 (expected 740)
run 4: grand 794208 (expected 822257), held cases 73815 (expected 73815), held-run notes 455 (expected 740)
run 5: grand 214122 (expected 822257), held cases 19699 (expected 73815), held-run notes 51 (expected 740), a worker thread crashed
run 6: grand 801391 (expected 822257), held cases 73704 (expected 73815), held-run notes 622 (expected 740)
run 7: grand 772453 (expected 822257), held cases 73815 (expected 73815), held-run notes 367 (expected 740)
run 8: grand 765841 (expected 822257), held cases 73737 (expected 73815), held-run notes 557 (expected 740)
run 9: grand 790776 (expected 822257), held cases 73815 (expected 73815), held-run notes 414 (expected 740)
--- 500 runs on 8 threads: 500 wrong, 136 with a crashed worker, 0 correct
--- log readers opened: 75000, closed: 0

$ java -cp target/classes BatchTally stress 500 8   # try 3
run 0: grand 475040 (expected 822257), held cases 47019 (expected 73815), held-run notes 379 (expected 740), a worker thread crashed
run 1: grand 679881 (expected 822257), held cases 67401 (expected 73815), held-run notes 558 (expected 740), a worker thread crashed
run 2: grand 774067 (expected 822257), held cases 73681 (expected 73815), held-run notes 666 (expected 740)
run 3: grand 787576 (expected 822257), held cases 73815 (expected 73815), held-run notes 623 (expected 740)
run 4: grand 720806 (expected 822257), held cases 73815 (expected 73815), held-run notes 360 (expected 740)
run 5: grand 792459 (expected 822257), held cases 73815 (expected 73815), held-run notes 606 (expected 740)
run 6: grand 798768 (expected 822257), held cases 73815 (expected 73815), held-run notes 523 (expected 740)
run 7: grand 791488 (expected 822257), held cases 73620 (expected 73815), held-run notes 605 (expected 740)
run 8: grand 794076 (expected 822257), held cases 73657 (expected 73815), held-run notes 606 (expected 740)
run 9: grand 266556 (expected 822257), held cases 24673 (expected 73815), held-run notes 111 (expected 740), a worker thread crashed
--- 500 runs on 8 threads: 500 wrong, 119 with a crashed worker, 0 correct
--- log readers opened: 75000, closed: 0

$ java -cp target/classes BatchTally stress 500 8   # try 4
run 0: grand 440757 (expected 822257), held cases 44459 (expected 73815), held-run notes 347 (expected 740), a worker thread crashed
run 1: grand 548155 (expected 822257), held cases 49850 (expected 73815), held-run notes 429 (expected 740), a worker thread crashed
run 2: grand 663518 (expected 822257), held cases 61591 (expected 73815), held-run notes 528 (expected 740), a worker thread crashed
run 3: grand 804813 (expected 822257), held cases 73753 (expected 73815), held-run notes 667 (expected 740)
run 4: grand 793042 (expected 822257), held cases 73815 (expected 73815), held-run notes 622 (expected 740)
run 5: grand 266346 (expected 822257), held cases 24843 (expected 73815), held-run notes 113 (expected 740), a worker thread crashed
run 6: grand 779557 (expected 822257), held cases 73815 (expected 73815), held-run notes 557 (expected 740)
run 7: grand 695419 (expected 822257), held cases 69629 (expected 73815), held-run notes 551 (expected 740), a worker thread crashed
run 8: grand 733013 (expected 822257), held cases 73815 (expected 73815), held-run notes 609 (expected 740)
run 9: grand 800226 (expected 822257), held cases 73815 (expected 73815), held-run notes 558 (expected 740)
--- 500 runs on 8 threads: 500 wrong, 131 with a crashed worker, 0 correct
--- log readers opened: 75000, closed: 0

$ java -cp target/classes BatchTally stress 500 8   # try 5
run 0: grand 450667 (expected 822257), held cases 45782 (expected 73815), held-run notes 360 (expected 740), a worker thread crashed
run 1: grand 628338 (expected 822257), held cases 57921 (expected 73815), held-run notes 515 (expected 740), a worker thread crashed
run 2: grand 566387 (expected 822257), held cases 73815 (expected 73815), held-run notes 609 (expected 740)
run 3: grand 794759 (expected 822257), held cases 73815 (expected 73815), held-run notes 633 (expected 740)
run 4: grand 799050 (expected 822257), held cases 62908 (expected 73815), held-run notes 571 (expected 740)
run 5: grand 786682 (expected 822257), held cases 73815 (expected 73815), held-run notes 520 (expected 740)
run 6: grand 229284 (expected 822257), held cases 21794 (expected 73815), held-run notes 76 (expected 740), a worker thread crashed
run 7: grand 776448 (expected 822257), held cases 73815 (expected 73815), held-run notes 375 (expected 740)
run 8: grand 392224 (expected 822257), held cases 37397 (expected 73815), held-run notes 246 (expected 740), a worker thread crashed
run 9: grand 389038 (expected 822257), held cases 37033 (expected 73815), held-run notes 246 (expected 740), a worker thread crashed
--- 500 runs on 8 threads: 500 wrong, 131 with a crashed worker, 0 correct
--- log readers opened: 75000, closed: 0
```

Effect of thread count (1 and 2 threads: two tries each; 16 threads: the five tries above):

| Command | Wrong | With a crashed worker | Readers opened / closed |
|---|---|---|---|
| `stress 200 1` | 0 of 200 | 0 | 30,000 / 0 |
| `stress 200 2` | 200 of 200 | 7 to 14 | 30,000 / 0 |
| `stress 200 16` | 200 of 200 | 37 to 53 | 30,000 / 0 |

Raw output:

```text
$ java -cp target/classes BatchTally stress 200 1   # try 1
--- 200 runs on 1 threads: 0 wrong, 0 with a crashed worker, 200 correct
--- log readers opened: 30000, closed: 0

$ java -cp target/classes BatchTally stress 200 1   # try 2
--- 200 runs on 1 threads: 0 wrong, 0 with a crashed worker, 200 correct
--- log readers opened: 30000, closed: 0

$ java -cp target/classes BatchTally stress 200 2   # try 1
run 0: grand 663977 (expected 822257), held cases 60549 (expected 73815), held-run notes 554 (expected 740), a worker thread crashed
run 1: grand 794996 (expected 822257), held cases 72672 (expected 73815), held-run notes 643 (expected 740), a worker thread crashed
run 2: grand 798907 (expected 822257), held cases 73815 (expected 73815), held-run notes 645 (expected 740)
run 3: grand 804119 (expected 822257), held cases 73719 (expected 73815), held-run notes 676 (expected 740)
run 4: grand 697385 (expected 822257), held cases 63311 (expected 73815), held-run notes 551 (expected 740), a worker thread crashed
run 5: grand 805400 (expected 822257), held cases 73815 (expected 73815), held-run notes 658 (expected 740)
run 6: grand 802646 (expected 822257), held cases 73815 (expected 73815), held-run notes 652 (expected 740)
run 7: grand 798073 (expected 822257), held cases 73815 (expected 73815), held-run notes 623 (expected 740)
run 8: grand 800764 (expected 822257), held cases 73815 (expected 73815), held-run notes 675 (expected 740)
run 9: grand 308509 (expected 822257), held cases 29233 (expected 73815), held-run notes 165 (expected 740), a worker thread crashed
--- 200 runs on 2 threads: 200 wrong, 14 with a crashed worker, 0 correct
--- log readers opened: 30000, closed: 0

$ java -cp target/classes BatchTally stress 200 2   # try 2
run 0: grand 706768 (expected 822257), held cases 63664 (expected 73815), held-run notes 599 (expected 740), a worker thread crashed
run 1: grand 224816 (expected 822257), held cases 21297 (expected 73815), held-run notes 75 (expected 740), a worker thread crashed
run 2: grand 804473 (expected 822257), held cases 73815 (expected 73815), held-run notes 678 (expected 740)
run 3: grand 801119 (expected 822257), held cases 73815 (expected 73815), held-run notes 689 (expected 740)
run 4: grand 797183 (expected 822257), held cases 73689 (expected 73815), held-run notes 694 (expected 740)
run 5: grand 799683 (expected 822257), held cases 73815 (expected 73815), held-run notes 660 (expected 740)
run 6: grand 804159 (expected 822257), held cases 73815 (expected 73815), held-run notes 668 (expected 740)
run 7: grand 808417 (expected 822257), held cases 73815 (expected 73815), held-run notes 681 (expected 740)
run 8: grand 808028 (expected 822257), held cases 73815 (expected 73815), held-run notes 687 (expected 740)
run 9: grand 812157 (expected 822257), held cases 73815 (expected 73815), held-run notes 711 (expected 740)
--- 200 runs on 2 threads: 200 wrong, 7 with a crashed worker, 0 correct
--- log readers opened: 30000, closed: 0
```

Sample wrong runs, copied from the output of try 1 of `stress` above (16 threads):

| Grand total (correct: 822,257) | Held cases (correct: 73,815) | Warnings (correct: 740) | Worker crashed? | What it shows |
|---|---|---|---|---|
| 488,967 | 49,961 | 401 | yes | A crash drops the rest of a file (defects 1 and 2) |
| 790,210 | 73,815 | 572 | no | Lost total updates (defect 3) and lost warnings (defect 1) |
| 696,932 | 73,560 | 602 | no | Lost held-case updates (defect 5) |

Results change from try to try, as expected when threads race. Compare before and after using
the same commands over several tries. **Target after the fixes:** 0 wrong, 0 crashed workers,
and readers opened equal to readers closed, every time.