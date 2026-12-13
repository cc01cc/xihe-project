/**
 * CP target preparation for `stack-run`: isolate the build directory, check build-info
 * freshness (stale/missing/dirty ⇒ rebuild from HEAD), stamp build-info, write the build
 * pointer and return the XIHE_BUILD_COMMIT state. Split out of stack-run.mts to keep the
 * entry under the 500-line product budget.
 */
import { join } from "node:path";
import { buildCommitForBoot } from "./lib/build-commit-env.mts";
import {
  buildInfoPath,
  cpTargetDir,
  evaluateCpFreshness,
  gitHead,
  mavenTargetDirArg,
  shortSha,
  writeBuildInfo,
} from "./lib/cp-build-info.mts";
import { cpBuildRoot, resolveCpTargetDir, writePointer } from "./lib/cp-build-dir.mts";
import { describeBuildVerdict, runToolSync } from "./stack-run-targets.mts";

export function prepareCpBoot({ rest, env, derived, projectRoot }) {
  const cpDir = join(projectRoot, "packages", "control-plane"),
    head = gitHead({ cwd: projectRoot }),
    noRebuild = rest.includes("--no-rebuild");
  const toolOptions = (env.JAVA_TOOL_OPTIONS ?? "").trim();
  const restartOff = "-Dspring.devtools.restart.enabled=false";
  if (!toolOptions.includes(restartOff)) {
    env.JAVA_TOOL_OPTIONS = toolOptions ? `${toolOptions} ${restartOff}` : restartOff;
  }
  const layout = resolveCpTargetDir({
    stackId: derived.stackId,
    env,
    commit: head.commit,
    dirty: head.dirty,
  });
  if (layout.source === "derived") {
    env.XIHE_CP_TARGET_DIR = layout.targetDir;
  }
  const targetDir = cpTargetDir({ projectRoot, env });
  console.error(
    `[stack] cp build dir: ${targetDir} source=${layout.source}`
    + ` stack=${derived.stackId} commit=${shortSha(head.commit) || "(unknown)"} dirty=${head.dirty}`,
  );
  if (layout.source === "unresolved") {
    console.error(
      `[stack] WARNING: ${layout.reason}; falling back to the in-checkout target/ (no isolation)`,
    );
  }
  let verdict = evaluateCpFreshness({ targetDir, headCommit: head.commit });
  console.error(`[stack] cp build-info: ${describeBuildVerdict(verdict, head)}`);
  if (verdict.status === "stale" || verdict.status === "missing" || verdict.status === "dirty") {
    const notFromHead =
      verdict.status === "dirty"
        ? `cp classes were built from a dirty tree (${verdict.reason})`
        : `cp classes are not from HEAD (${verdict.reason})`;
    if (noRebuild) {
      console.error(
        `[stack] WARNING: ${notFromHead}; --no-rebuild keeps them —`
        + " this CP may serve code that develop already fixed",
      );
    } else {
      console.error(
        `[stack] ${notFromHead}; rebuilding from HEAD`
        + " (mvn -q -DskipTests clean compile) — pass --no-rebuild to skip this",
      );
      const rebuild = runToolSync(
        "mvn",
        [
          "-q",
          "-DskipTests",
          "clean",
          "compile",
          ...(env.XIHE_CP_TARGET_DIR
            ? [`-Dxihe.target.dir=${mavenTargetDirArg(env.XIHE_CP_TARGET_DIR)}`]
            : []),
        ],
        { cwd: cpDir, env, stdio: "inherit" },
      );
      if (rebuild.status !== 0) {
        console.error(
          `[stack] ERROR: cp rebuild failed (exit ${rebuild.status ?? "null"}); refusing to boot a stale CP`,
        );
        process.exit(rebuild.status ?? 1);
      }
      if (head.commit) {
        writeBuildInfo({ targetDir, commit: head.commit, dirty: head.dirty });
        console.error(`[stack] cp rebuild OK; stamped ${buildInfoPath(targetDir)}`);
      }
      verdict = evaluateCpFreshness({ targetDir, headCommit: head.commit });
      console.error(`[stack] cp build-info after rebuild: ${describeBuildVerdict(verdict, head)}`);
    }
  } else if (verdict.status === "unverified") {
    console.error(`[stack] WARNING: cp freshness unverified (${verdict.reason}); booting as-is`);
  }
  console.error(
    `[stack] cp.build commit=${shortSha(verdict.fileCommit) || "(none)"}`
    + ` built=${verdict.builtAt || "(none)"}`
    + ` dirty=${verdict.dirty === null ? "?" : verdict.dirty}`,
  );
  try {
    writePointer({
      root: layout.root ?? cpBuildRoot({ env }),
      stackId: derived.stackId,
      pointer: {
        targetDir,
        commit: verdict.fileCommit ?? head.commit ?? null,
        dirty: verdict.dirty ?? head.dirty ?? null,
        verdict: verdict.status,
        builtAt: verdict.builtAt ?? null,
        startedAt: new Date().toISOString(),
        source: layout.source,
      },
    });
  } catch (error) {
    console.error(`[stack] WARNING: could not write the cp build pointer: ${error.message}`);
  }
  return buildCommitForBoot({
    cpBuild: { verdict: verdict.status, targetDir, file: verdict.file ?? null },
  });
}
