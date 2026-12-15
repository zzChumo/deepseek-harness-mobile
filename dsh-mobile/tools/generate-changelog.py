#!/usr/bin/env python3
"""Generate Conventional Commits changelogs for Harness (dsh-mobile downstream fork).

Zero external dependencies (Python 3 stdlib only). Mirrors the grouping and formatting
rules defined in `cliff.toml`, and supports two modes:

  1. Full downstream changelog across tags (default):
       python3 dsh-mobile/tools/generate-changelog.py --output CHANGELOG.md

  2. Single-release notes between two git refs:
       python3 dsh-mobile/tools/generate-changelog.py --from v1.0.44 --to HEAD \
         --title 1.0.45 --output RELEASE_NOTES.md
"""

from __future__ import annotations

import argparse
import datetime as dt
import re
import subprocess
import sys
from collections import defaultdict
from dataclasses import dataclass
from pathlib import Path
from typing import Iterable

REPO_URL = "https://github.com/zzChumo/deepseek-harness-mobile"
DEFAULT_SINCE_REF = "053b0a63c332a893eddec21ce04083ea80d47d3c"

CONVENTIONAL_RE = re.compile(
    r"^(?P<type>[a-z]+)(?:\((?P<scope>[^)]+)\))?(?P<breaking>!)?:\s*(?P<desc>.+)$"
)
SKIP_SUBJECT_RES = [
    re.compile(r"^docs\(changelog\):", re.IGNORECASE),
    re.compile(r"^build:.*version stamp", re.IGNORECASE),
    re.compile(r"^Merge\b"),
]

# Ordered sections matching cliff.toml
GROUPS: list[tuple[str, tuple[str, ...]]] = [
    ("Features", ("feat",)),
    ("Bug Fixes", ("fix",)),
    ("Performance", ("perf",)),
    ("Refactoring", ("refactor",)),
    ("Testing", ("test",)),
    ("CI & Packaging", ("ci", "build", "packaging")),
    ("Documentation", ("docs",)),
    ("Miscellaneous", ("chore",)),
]
TYPE_TO_GROUP: dict[str, str] = {
    t: title for title, types in GROUPS for t in types
}
GROUP_ORDER: dict[str, int] = {title: idx for idx, (title, _) in enumerate(GROUPS)}

HEADER = """# Harness (dsh-mobile) Changelog

All notable downstream changes to Harness (`dsh-mobile`) are documented here.
Generated automatically from Conventional Commits.
"""


@dataclass(frozen=True)
class Commit:
    sha: str
    short_sha: str
    date: str
    commit_type: str
    scope: str | None
    breaking: bool
    description: str


def run_git(*args: str) -> str:
    proc = subprocess.run(
        ["git", *args],
        check=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
    )
    return proc.stdout


def parse_commit(sha: str, date: str, subject: str) -> Commit | None:
    subject = subject.strip()
    if not subject:
        return None
    for skip_re in SKIP_SUBJECT_RES:
        if skip_re.search(subject):
            return None
    match = CONVENTIONAL_RE.match(subject)
    if not match:
        return None
    ctype = match.group("type")
    if ctype not in TYPE_TO_GROUP:
        return None
    scope = match.group("scope")
    desc = match.group("desc").strip()
    if desc:
        desc = desc[0].upper() + desc[1:]
    return Commit(
        sha=sha,
        short_sha=sha[:8],
        date=date,
        commit_type=ctype,
        scope=scope,
        breaking=bool(match.group("breaking")),
        description=desc,
    )


def collect_commits(rev_range: str, first_parent: bool = False) -> list[Commit]:
    args = ["log", "--no-merges", "--format=%H%x1f%cs%x1f%s"]
    if first_parent:
        args.append("--first-parent")
    args.append(rev_range)
    raw = run_git(*args)
    commits: list[Commit] = []
    for line in raw.splitlines():
        if not line.strip():
            continue
        parts = line.split("\x1f", 2)
        if len(parts) != 3:
            continue
        parsed = parse_commit(parts[0], parts[1], parts[2])
        if parsed is not None:
            commits.append(parsed)
    return commits


def render_section(
    title: str,
    date: str | None,
    commits: Iterable[Commit],
) -> str:
    by_group: dict[str, list[Commit]] = defaultdict(list)
    for c in commits:
        by_group[TYPE_TO_GROUP[c.commit_type]].append(c)

    heading = f"## [{title}]" if not date else f"## [{title}] - {date}"
    lines = [heading]
    if not by_group:
        lines.append("")
        lines.append("_No notable changes._")
        return "\n".join(lines)

    for group_name in sorted(by_group.keys(), key=lambda g: GROUP_ORDER[g]):
        lines.append("")
        lines.append(f"### {group_name}")
        lines.append("")
        for c in by_group[group_name]:
            prefix = f"**{c.scope}**: " if c.scope else ""
            breaking = "**BREAKING** " if c.breaking else ""
            link = f"[`{c.short_sha}`]({REPO_URL}/commit/{c.sha})"
            lines.append(f"- {breaking}{prefix}{c.description} ({link})")
    return "\n".join(lines)


def list_downstream_tags(target_ref: str, since_ref: str | None) -> list[tuple[str, str, str]]:
    """Return `(tag_name, effective_commit_on_branch, date)` ordered newest -> oldest.

    Only tags strictly descending from `since_ref` on `target_ref` are included.
    Also handles release tags created on merge commits (e.g. on `master`) by mapping
    their parent back onto `target_ref`.
    """
    since_sha: str | None = None
    if since_ref:
        since_sha = run_git("rev-parse", f"{since_ref}^{{commit}}").strip()
        branch_commits = set(
            run_git("rev-list", f"{since_sha}..{target_ref}").splitlines()
        )
    else:
        branch_commits = set(run_git("rev-list", target_ref).splitlines())

    raw = run_git(
        "for-each-ref",
        "--sort=-creatordate",
        "--format=%(refname:short)%09%(objectname)%09%(*objectname)%09%(creatordate:short)",
        "refs/tags/v*",
    )

    tags: list[tuple[str, str, str]] = []
    seen_commits: set[str] = set()
    for line in raw.splitlines():
        if not line.strip():
            continue
        name, obj_sha, peeled_sha, date = line.split("\t")
        commit_sha = peeled_sha or obj_sha

        effective: str | None = None
        if commit_sha in branch_commits:
            effective = commit_sha
        else:
            parents = run_git("rev-list", "--parents", "-n", "1", commit_sha).strip().split()[1:]
            for parent in parents:
                if parent in branch_commits:
                    effective = parent
                    break
        if effective is None:
            continue

        if effective in seen_commits:
            continue
        seen_commits.add(effective)
        tags.append((name, effective, date))

    return tags


def generate_full_changelog(target_ref: str, since_ref: str | None) -> str:
    tags = list_downstream_tags(target_ref, since_ref)
    sections: list[str] = [HEADER.rstrip()]

    # Unreleased commits above the newest tag
    if tags:
        newest_sha = tags[0][1]
        unreleased = collect_commits(f"{newest_sha}..{target_ref}")
        if unreleased:
            sections.append(render_section("Unreleased", None, unreleased))
    else:
        rev_range = f"{since_ref}..{target_ref}" if since_ref else target_ref
        sections.append(render_section("Unreleased", None, collect_commits(rev_range)))

    for idx, (tag_name, commit_sha, date) in enumerate(tags):
        if idx + 1 < len(tags):
            prev_sha = tags[idx + 1][1]
            rev_range = f"{prev_sha}..{commit_sha}"
        elif since_ref:
            rev_range = f"{since_ref}..{commit_sha}"
        else:
            rev_range = commit_sha
        commits = collect_commits(rev_range)
        if not commits:
            continue
        clean_version = tag_name.lstrip("v")
        sections.append(render_section(clean_version, date, commits))

    return "\n\n".join(sections) + "\n"


def generate_range_notes(from_ref: str, to_ref: str, title: str | None) -> str:
    commits = collect_commits(f"{from_ref}..{to_ref}")
    date = dt.date.today().isoformat()
    label = (title or to_ref).lstrip("v")
    body = render_section(label, date, commits)
    return f"# Release Notes — {label}\n\n_Range: `{from_ref}..{to_ref}`_\n\n{body}\n"


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(
        description="Generate Conventional Commits changelog for Harness (dsh-mobile)."
    )
    parser.add_argument("--from", dest="from_ref", help="Start ref for single-release notes mode")
    parser.add_argument("--to", dest="to_ref", default="HEAD", help="End ref (default: HEAD)")
    parser.add_argument("--title", help="Section title for single-release notes mode")
    parser.add_argument(
        "--since-ref",
        "--since-tag",
        dest="since_ref",
        default=DEFAULT_SINCE_REF,
        help=f"Lower-bound git ref for full changelog mode (default: {DEFAULT_SINCE_REF[:8]})",
    )
    parser.add_argument("-o", "--output", type=Path, help="Output Markdown path (prints to stdout if omitted)")
    args = parser.parse_args(argv)

    since_ref = args.since_ref or None
    if args.from_ref:
        content = generate_range_notes(args.from_ref, args.to_ref, args.title)
    else:
        content = generate_full_changelog(args.to_ref, since_ref)

    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(content, encoding="utf-8")
        print(f"Wrote {args.output} ({len(content)} bytes)")
    else:
        sys.stdout.write(content)
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
