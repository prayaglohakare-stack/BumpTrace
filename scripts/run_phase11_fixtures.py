#!/usr/bin/env python3
"""
Controlled end-to-end Maven fixture runner for BumpTrace (Phase 11E).

Runs 8 self-contained fixtures (A-H) through the packaged BumpTrace CLI JAR
against real Maven builds using an isolated temporary Maven local repository.
Works from a fresh checkout with no hardcoded machine paths.

Prerequisites:
  - OpenJDK 21 (set JAVA_HOME or ensure `java` is on PATH)
  - Apache Maven 3.9+ (`mvn` on PATH)
  - Built shaded JAR: `mvn -B clean verify` (produces target/bumptrace-0.1.0-SNAPSHOT.jar)
  - Network access on first run to fetch standard Maven plugins and JUnit 5
"""
import argparse
import json
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_JAR = REPO_ROOT / "target" / "bumptrace-0.1.0-SNAPSHOT.jar"


def detect_java(java_home_arg: str | None) -> tuple[str | None, str]:
    java_home = java_home_arg or os.environ.get("JAVA_HOME")
    if java_home:
        candidate = Path(java_home) / "bin" / ("java.exe" if os.name == "nt" else "java")
        if candidate.exists():
            return java_home, str(candidate)
    which_java = shutil.which("java")
    if which_java:
        return java_home, which_java
    raise RuntimeError("Java executable not found. Set JAVA_HOME to OpenJDK 21 or add `java` to PATH.")


def detect_mvn() -> str:
    which_mvn = shutil.which("mvn")
    if which_mvn:
        return which_mvn
    raise RuntimeError("Maven executable (`mvn`) not found on PATH.")


def write(path: Path, content: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content, encoding="utf-8")


def install_lib(mvn: str, java_home: str | None, m2_repo: Path,
                group: str, artifact: str, version: str,
                java_src: str, extra_deps: str = "", filename: str = "Lib.java") -> None:
    with tempfile.TemporaryDirectory(prefix="bt-lib-") as d:
        root = Path(d)
        write(root / "pom.xml", f"""<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>{group}</groupId>
  <artifactId>{artifact}</artifactId>
  <version>{version}</version>
  <properties>
    <maven.compiler.source>21</maven.compiler.source>
    <maven.compiler.target>21</maven.compiler.target>
  </properties>
  {extra_deps}
</project>
""")
        write(root / "src/main/java/demo" / filename, java_src)
        env = dict(os.environ)
        if java_home:
            env["JAVA_HOME"] = java_home
        subprocess.run(
            [mvn, "-B", "-ntp", "-q", f"-Dmaven.repo.local={m2_repo}", "install", "-DskipTests"],
            cwd=root, env=env, check=True,
        )


def run_bumptrace(java: str, java_home: str | None, jar: Path,
                  case_id: str, pre: Path, brk: Path, out: Path, local_repo: Path,
                  goals: str = "test", repeat: int = 2, offline: bool = False) -> dict:
    out.mkdir(parents=True, exist_ok=True)
    json_out = out / "report.json"
    html_out = out / "report.html"
    cmd = [
        java, "-jar", str(jar), "analyze",
        "--case-id", case_id,
        "--project", f"fixture/{case_id}",
        "--pre", str(pre),
        "--breaking", str(brk),
        "--json-out", str(json_out),
        "--html-out", str(html_out),
        "--local-repo", str(local_repo),
        "--goals", goals,
        "--repeat-confirmations", str(repeat),
        "--timeout-seconds", "120",
    ]
    if offline:
        cmd.append("--offline")
    env = dict(os.environ)
    if java_home:
        env["JAVA_HOME"] = java_home
    proc = subprocess.run(cmd, env=env, capture_output=True, text=True)
    if not json_out.exists():
        return {"error": f"No report.json (exit={proc.returncode}): {proc.stderr[-300:]}"}
    report = json.loads(json_out.read_text(encoding="utf-8"))
    verdict = report.get("summaryVerdict", "")
    prefix = verdict.split(" ")[0] if verdict else ""
    return {
        "exit": proc.returncode,
        "verdict_prefix": prefix,
        "verdict": verdict,
        "pre_status": report["preBuild"]["status"],
        "brk_status": report["breakingBuild"]["status"],
        "brk_cat": report["breakingBuild"]["failureCategory"],
        "changed": len(report["dependencyDiff"]["changed"]),
        "added": len(report["dependencyDiff"]["added"]),
        "removed": len(report["dependencyDiff"]["removed"]),
        "html_exists": html_out.exists() and html_out.stat().st_size > 1000,
    }


def make_app(root: Path, lib_version: str, app_src: str, test_src: str | None = None,
             dep_group: str = "demo.bt", dep_artifact: str = "greet") -> None:
    test_dep = ""
    if test_src:
        test_dep = """<dependency>
      <groupId>org.junit.jupiter</groupId>
      <artifactId>junit-jupiter</artifactId>
      <version>5.11.4</version>
      <scope>test</scope>
    </dependency>"""
    write(root / "pom.xml", f"""<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>demo.app</groupId>
  <artifactId>sample</artifactId>
  <version>1.0.0</version>
  <properties>
    <maven.compiler.source>21</maven.compiler.source>
    <maven.compiler.target>21</maven.compiler.target>
  </properties>
  <dependencies>
    <dependency>
      <groupId>{dep_group}</groupId>
      <artifactId>{dep_artifact}</artifactId>
      <version>{lib_version}</version>
    </dependency>
    {test_dep}
  </dependencies>
  <build>
    <plugins>
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-surefire-plugin</artifactId>
        <version>3.5.3</version>
      </plugin>
    </plugins>
  </build>
</project>
""")
    write(root / "src/main/java/demo/App.java", app_src)
    if test_src:
        write(root / "src/test/java/demo/AppTest.java", test_src)


def main() -> int:
    parser = argparse.ArgumentParser(description="Run BumpTrace Phase 11E controlled Maven fixtures (A-H).")
    parser.add_argument("--jar", type=Path, default=DEFAULT_JAR, help="Path to shaded BumpTrace JAR.")
    parser.add_argument("--java-home", default=None, help="Optional JAVA_HOME for BumpTrace and Maven builds.")
    parser.add_argument("--output-dir", type=Path, default=None,
                        help="Optional directory to keep generated fixture reports (defaults to temp dir).")
    args = parser.parse_args()

    jar = args.jar.resolve()
    if not jar.exists():
        print(f"Missing JAR: {jar}. Run `mvn -B clean verify` first.", file=sys.stderr)
        return 2

    java_home, java = detect_java(args.java_home)
    mvn = detect_mvn()

    with tempfile.TemporaryDirectory(prefix="bumptrace-p11-fixtures-") as td:
        base = Path(td)
        m2_repo = base / "m2-repo"
        m2_repo.mkdir(parents=True, exist_ok=True)
        reports_root = args.output_dir.resolve() if args.output_dir else base / "reports"
        reports_root.mkdir(parents=True, exist_ok=True)

        # Synthetic libraries installed strictly into the isolated temporary repository.
        install_lib(mvn, java_home, m2_repo, "demo.bt", "greet", "1.0",
                    'package demo; public class Lib { public static String hello() { return "hi"; } }')
        install_lib(mvn, java_home, m2_repo, "demo.bt", "greet", "2.0",
                    'package demo; public class Lib { public static String greet() { return "hi"; } }')
        install_lib(mvn, java_home, m2_repo, "demo.bt", "greet", "1.1",
                    'package demo; public class Lib { public static String hello() { return "hi"; } public static String extra() { return "ok"; } }')
        install_lib(mvn, java_home, m2_repo, "demo.bt", "greet", "2.1",
                    'package demo; public class Lib { public static String hello() { return "bye"; } }')
        install_lib(mvn, java_home, m2_repo, "demo.bt", "mid", "1.0",
                    'package demo; public class Mid { public static String call() { return "mid"; } }',
                    """<dependencies><dependency><groupId>demo.bt</groupId><artifactId>greet</artifactId><version>1.0</version></dependency></dependencies>""",
                    filename="Mid.java")
        install_lib(mvn, java_home, m2_repo, "demo.bt", "mid", "2.0",
                    'package demo; public class Mid { public static String call() { return "mid"; } }',
                    """<dependencies><dependency><groupId>demo.bt</groupId><artifactId>greet</artifactId><version>2.0</version></dependency></dependencies>""",
                    filename="Mid.java")

        results = []

        # Fixture A: Compilation failure caused by direct dep upgrade 1.0 -> 2.0
        fa = base / "A"
        make_app(fa / "pre", "1.0", 'package demo; public class App { public String run() { return Lib.hello(); } }')
        make_app(fa / "brk", "2.0", 'package demo; public class App { public String run() { return Lib.hello(); } }')
        r = run_bumptrace(java, java_home, jar, "fixture-A-compile", fa / "pre", fa / "brk", reports_root / "A", m2_repo, goals="compile", repeat=2)
        results.append(("A: Compilation regression", "CONFIRMED_CAUSE", r))

        # Fixture B: Test failure caused by behavioral dep upgrade 1.0 -> 2.1
        fb = base / "B"
        test_src = 'package demo; import org.junit.jupiter.api.*; public class AppTest { @Test void ok() { Assertions.assertEquals("hi", new App().run()); } }'
        make_app(fb / "pre", "1.0", 'package demo; public class App { public String run() { return Lib.hello(); } }', test_src)
        make_app(fb / "brk", "2.1", 'package demo; public class App { public String run() { return Lib.hello(); } }', test_src)
        r = run_bumptrace(java, java_home, jar, "fixture-B-test", fb / "pre", fb / "brk", reports_root / "B", m2_repo, goals="test", repeat=2)
        results.append(("B: Test/runtime regression", "CONFIRMED_CAUSE", r))

        # Fixture C: Compatible dependency upgrade 1.0 -> 1.1 (no failure)
        fc = base / "C"
        make_app(fc / "pre", "1.0", 'package demo; public class App { public String run() { return Lib.hello(); } }')
        make_app(fc / "brk", "1.1", 'package demo; public class App { public String run() { return Lib.hello(); } }')
        r = run_bumptrace(java, java_home, jar, "fixture-C-compatible", fc / "pre", fc / "brk", reports_root / "C", m2_repo, goals="compile", repeat=2)
        results.append(("C: Compatible upgrade (PASS/PASS)", "INCONCLUSIVE", r))

        # Fixture D: Failure unrelated to dependency change (source edit breaks compilation while dep stays 1.0)
        fd = base / "D"
        make_app(fd / "pre", "1.0", 'package demo; public class App { public String run() { return Lib.hello(); } }')
        make_app(fd / "brk", "1.0", 'package demo; public class App { public String run() { return MissingType.boom(); } }')
        r = run_bumptrace(java, java_home, jar, "fixture-D-unrelated", fd / "pre", fd / "brk", reports_root / "D", m2_repo, goals="compile", repeat=2)
        results.append(("D: Unrelated source failure", "REPRODUCED_BUT_UNCONFIRMED", r))

        # Fixture E: Multi-module reactor with child-module regression
        fe = base / "E"
        for side, ver in [("pre", "1.0"), ("brk", "2.0")]:
            mod_root = fe / side
            write(mod_root / "pom.xml", """<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>demo.mm</groupId><artifactId>reactor</artifactId><version>1.0</version>
  <packaging>pom</packaging>
  <modules><module>mod-a</module><module>mod-b</module></modules>
</project>""")
            write(mod_root / "mod-a/pom.xml", """<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>demo.mm</groupId><artifactId>reactor</artifactId><version>1.0</version></parent>
  <artifactId>mod-a</artifactId>
  <properties><maven.compiler.source>21</maven.compiler.source><maven.compiler.target>21</maven.compiler.target></properties>
</project>""")
            write(mod_root / "mod-a/src/main/java/demo/A.java", 'package demo; public class A {}')
            write(mod_root / "mod-b/pom.xml", f"""<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>demo.mm</groupId><artifactId>reactor</artifactId><version>1.0</version></parent>
  <artifactId>mod-b</artifactId>
  <properties><maven.compiler.source>21</maven.compiler.source><maven.compiler.target>21</maven.compiler.target></properties>
  <dependencies><dependency><groupId>demo.bt</groupId><artifactId>greet</artifactId><version>{ver}</version></dependency></dependencies>
</project>""")
            write(mod_root / "mod-b/src/main/java/demo/B.java", 'package demo; public class B { public String s() { return Lib.hello(); } }')
        r = run_bumptrace(java, java_home, jar, "fixture-E-multimodule", fe / "pre", fe / "brk", reports_root / "E", m2_repo, goals="compile", repeat=2)
        results.append(("E: Multi-module child regression", "CONFIRMED_CAUSE", r))

        # Fixture F: Transitive dependency mediation (mid 1.0->2.0 pulls greet 1.0->2.0)
        ff = base / "F"
        make_app(ff / "pre", "1.0", 'package demo; public class App { public String run() { return Lib.hello(); } }', dep_artifact="mid")
        make_app(ff / "brk", "2.0", 'package demo; public class App { public String run() { return Lib.hello(); } }', dep_artifact="mid")
        r = run_bumptrace(java, java_home, jar, "fixture-F-transitive", ff / "pre", ff / "brk", reports_root / "F", m2_repo, goals="compile", repeat=2)
        results.append(("F: Transitive mediation regression", "CONFIRMED_CAUSE", r))

        # Fixture G: Missing artifact in offline mode.
        # Expected ENVIRONMENT_ERROR (exit 2): Maven emits "Cannot access ... in offline mode",
        # so BumpTrace classifies it as an environment/cache availability constraint rather than
        # blaming a dependency update (contrast with online DEPENDENCY_RESOLUTION_FAILURE).
        fg = base / "G"
        make_app(fg / "pre", "1.0", 'package demo; public class App { public String run() { return Lib.hello(); } }')
        make_app(fg / "brk", "9.9.9-missing", 'package demo; public class App { public String run() { return Lib.hello(); } }')
        r = run_bumptrace(java, java_home, jar, "fixture-G-missing-repo", fg / "pre", fg / "brk", reports_root / "G", m2_repo, goals="compile", repeat=1, offline=True)
        results.append(("G: Missing artifact (offline)", "ENVIRONMENT_ERROR", r))

        # Fixture H: Flaky breaking test (uses a marker file outside workspace copy to fail every 2nd run)
        fh = base / "H"
        marker = fh / "flaky-counter.txt"
        flaky_test = f"""package demo;
import org.junit.jupiter.api.*;
import java.nio.file.*;
public class AppTest {{
  @Test void flaky() throws Exception {{
    Path p = Path.of("{marker}");
    int n = Files.exists(p) ? Integer.parseInt(Files.readString(p).trim()) : 0;
    Files.writeString(p, String.valueOf(n + 1));
    Assertions.assertTrue(n % 2 == 1, "flaky fail on run " + n);
  }}
}}"""
        make_app(fh / "pre", "1.0", 'package demo; public class App { public String run() { return Lib.hello(); } }',
                 'package demo; import org.junit.jupiter.api.*; public class AppTest { @Test void ok() { Assertions.assertTrue(true); } }')
        make_app(fh / "brk", "2.1", 'package demo; public class App { public String run() { return Lib.hello(); } }', flaky_test)
        r = run_bumptrace(java, java_home, jar, "fixture-H-flaky", fh / "pre", fh / "brk", reports_root / "H", m2_repo, goals="test", repeat=2)
        results.append(("H: Flaky breaking test (repeat=2)", "INCONCLUSIVE", r))

        print("\n=== PHASE 11E END-TO-END FIXTURE RESULTS ===")
        failures = 0
        for name, expected, res in results:
            actual = res.get("verdict_prefix", "ERROR")
            ok = (actual == expected)
            if not ok:
                failures += 1
            status = "PASS" if ok else "MISMATCH"
            print(f"[{status}] {name:36s} | expected={expected:27s} | actual={actual:27s} | pre={res.get('pre_status')} brk={res.get('brk_status')} ({res.get('brk_cat')}) | chg={res.get('changed')} html={res.get('html_exists')}")
            if not ok:
                print(f"       detail: {res}")
        if args.output_dir:
            print(f"Reports saved under: {reports_root}")
        return 1 if failures else 0


if __name__ == "__main__":
    raise SystemExit(main())
