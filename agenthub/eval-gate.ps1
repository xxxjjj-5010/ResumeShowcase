<#
    AgentHub QA eval gate - one command, non-zero exit on regression.

    Usage:
      powershell -NoProfile -ExecutionPolicy Bypass -File "E:\Projects\agenthub\eval-gate.ps1"
      powershell -NoProfile -ExecutionPolicy Bypass -File "E:\Projects\agenthub\eval-gate.ps1" -EvalOnly

    What it does:
      1. runs Maven (default: full `clean test` on the whole reactor, so the unit
         tests and the eval gate are checked together);
      2. archives the reports the test run wrote under agenthub-app/target/
         (eval-report.md, retrieval-eval-report.md, semantic-cache-report.md,
         session-thread-model-report.md, semantic-cache-threshold-transfer.md)
         to <project root>/, because `mvn clean` wipes target/ and the reports are
         meant to be kept and diffed against the next run. The three
         real-model-*.md reports are archived the same way when they exist;
      3. exits with Maven's exit code, so CI fails when a threshold is missed.

    What -EvalOnly runs (two classes, on purpose):
      QaEvalGateTest                 - end-to-end answers, threshold assertions;
      QaAnswerCriteriaSelfCheckTest  - the yardstick's own test: 8 counter-examples
                                       must fail, 4 good answers must pass.
      A gate that stays green while its criteria rot is worse than no gate, and
      that failure mode is invisible from the answer-level assertions alone.

    Why the gate is not just the unit tests:
      Unit tests assert "the code calls what it should". They stay green when an
      answer gets worse - e.g. when a retrieval threshold is raised and questions
      start being refused. The eval gate asserts end-to-end answers, which is the
      only layer where that regression is visible.

    Why -EvalOnly exists:
      While iterating on the eval set or on retrieval parameters, running all
      modules takes minutes. -EvalOnly runs just the gate (~10s) so the loop stays
      short; use the full run before pushing.

    Middleware-dependent tests are already covered by the full run:
      RedisBackedComponentsTest (agenthub-app) exercises the Redis-backed rate
      limiter, token quota, semantic cache and session memory against a REAL
      Redis. RetrievalRecallEvalTest (agenthub-app) exercises the retrieval
      layer against a REAL PostgreSQL + PGvector, comparing the in-memory
      stand-in against the real store and asserting the recall relationships.
      Both are picked up automatically by `clean test`; there is no switch to
      flip. When the middleware is not reachable each class is reported as
      *skipped* (Assumptions.abort), never as failed - so the gate keeps its
      promise that a checkout with no middleware installed still runs green. Do
      NOT turn that abort into a failure: it would make "no Docker" look like
      "broken code".

    NOTE: this file is intentionally ASCII-only. Windows PowerShell 5.1 reads
    .ps1 files as ANSI when there is no BOM, so non-ASCII comments here would be
    garbled - and a garbled string literal can change behaviour silently.
#>

[CmdletBinding()]
param(
    [switch]$EvalOnly,
    [string]$LogFile = "E:\Projects\_tmp\eval-gate.log"
)

$ErrorActionPreference = "Continue"

$root = "E:\Projects\agenthub"
$mvnHelper = "E:\Projects\_tmp\run-mvn.ps1"

# Reports the test run writes under agenthub-app/target/, archived next to this
# script. They live in target/ because the tests produce them, but they are kept
# because `mvn clean` wipes target/ and these are meant to be diffed run to run.
#   eval-report.md            - QA eval gate (answer-level, threshold assertions)
#   retrieval-eval-report.md  - Recall@k / MRR, in-memory stand-in vs real PGvector
#   semantic-cache-report.md  - cache hit rate + threshold calibration
#   session-thread-model-report.md - virtual vs platform thread model: cross-talk gate
#   semantic-cache-threshold-transfer.md - a threshold is NOT portable across
#       embedding spaces (same samples, two vector spaces, recalibrated)
# Adding a report here is enough; the archive loop below picks it up.
# NOTE: keep this list in sync with every *.md a test writes under target/.
# A report that is produced but not listed here is wiped by `mvn clean` and
# silently lost - the assertions still run, but the evidence is gone.
$reports = @(
    "eval-report.md",
    "retrieval-eval-report.md",
    "semantic-cache-report.md",
    "session-thread-model-report.md",
    "semantic-cache-threshold-transfer.md"
)

# Written only by RealModelEvalTest, which runs only when AGENTHUB_EVAL_REAL_MODEL=1
# and AGENTHUB_MODEL_API_KEY are both set (a real network call costs money, so it is a
# separate opt-in, never implied by having a key). Absent in a normal run - that is
# expected, so the loop below stays quiet instead of printing NOT FOUND noise.
$realModelReports = @(
    "real-model-eval-report.md",
    "real-model-retrieval-report.md",
    "real-model-qa-report.md"
)

if ($EvalOnly) {
    # Two classes, not one. QaEvalGateTest asserts the end-to-end answers;
    # QaAnswerCriteriaSelfCheckTest asserts that the *criteria themselves* can still
    # reject bad answers (8 counter-examples must fail, 4 good ones must pass).
    # Without the second one the fast loop could stay green while the yardstick
    # quietly rotted - and a broken yardstick looks exactly like a healthy system.
    # Keep the comma unquoted: mvn.cmd forwards %* verbatim, and cmd does not split
    # on commas inside %*.
    $goals = "test -Dtest=QaEvalGateTest,QaAnswerCriteriaSelfCheckTest -Dsurefire.failIfNoSpecifiedTests=false"
} else {
    $goals = "clean test"
}

Write-Host "== AgentHub eval gate ==" -ForegroundColor Cyan
Write-Host "project : $root"
Write-Host "goals   : $goals"
Write-Host "log     : $LogFile"
Write-Host ""

powershell -NoProfile -ExecutionPolicy Bypass -File $mvnHelper -PomDir $root -Goals $goals -LogFile $LogFile
$code = $LASTEXITCODE

Write-Host ""
foreach ($name in $reports) {
    $src = Join-Path $root "agenthub-app\target\$name"
    $dst = Join-Path $root $name
    if (Test-Path $src) {
        Copy-Item $src $dst -Force
        Write-Host ("report  : " + $dst) -ForegroundColor Green
    } else {
        Write-Host ("report  : NOT FOUND (" + $src + ")") -ForegroundColor Yellow
    }
}

foreach ($name in $realModelReports) {
    $src = Join-Path $root "agenthub-app\target\$name"
    if (Test-Path $src) {
        $dst = Join-Path $root $name
        Copy-Item $src $dst -Force
        Write-Host ("real    : " + $dst) -ForegroundColor Green
    } else {
        Write-Host ("real    : (not run - needs AGENTHUB_EVAL_REAL_MODEL=1)") -ForegroundColor DarkGray
    }
}

$evalReport = Join-Path $root "eval-report.md"
if (Test-Path $evalReport) {
    Write-Host "---- eval-report.md head ----"
    Get-Content $evalReport -TotalCount 30
    Write-Host "-----------------------------"
}

Write-Host ""
if ($code -eq 0) {
    Write-Host "EVAL GATE: PASS" -ForegroundColor Green
} else {
    Write-Host "EVAL GATE: FAIL (exit $code) - see the report above and $LogFile" -ForegroundColor Red
}
exit $code
