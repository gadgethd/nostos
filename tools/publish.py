"""Verify and optionally publish a reviewed draft. No signing material is used here."""

import argparse
import json
import os
from pathlib import Path
import re
import subprocess
from tempfile import TemporaryDirectory

from verify_apk import check, output, verify


def api(route, *args):
    return json.loads(output("gh", "api", route, *args))


def notes(text):
    return text.replace("\r\n", "\n").strip()


def check_draft(tag, commit, releases):
    matches = [r for r in releases if r["tag_name"] == tag]
    check(len(matches) == 1, "Expected one release for this tag")
    draft = matches[0]
    check(draft["draft"] and not draft["prerelease"], "Expected an unpublished stable draft")
    check(draft["target_commitish"] == commit, "Draft target differs from this commit")
    check(draft["name"] == f"Nostos {tag}", "Unexpected release title")
    expected = Path("releases", f"{tag}.md").read_text(encoding="utf-8")
    check(notes(draft["body"] or "") == notes(expected), "Draft notes differ from the reviewed notes")
    name = f"Nostos-{tag}.apk"
    assets = draft["assets"]
    check(sorted(a["name"] for a in assets) == [name, name + ".sha256"], "Unexpected release assets")
    check(all(a["state"] == "uploaded" for a in assets), "Release uploads are incomplete")
    return draft


def repository_state(repo, data):
    check(data["full_name"].casefold() == repo.casefold(), "Unexpected release destination")
    check(data["visibility"] in ("private", "public"), "Unsupported repository visibility")
    check(not data["archived"] and not data["disabled"], "Repository is unavailable")
    return data["id"], data["visibility"]


def main(tag, publish):
    check(re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+", tag), "Invalid tag")
    repo = os.environ["GITHUB_REPOSITORY"]
    check(re.fullmatch(r"[\w.-]+/nostos", repo), "Expected the Nostos repository")
    root = f"repos/{repo}"
    destination = repository_state(repo, api(root))
    head = output("git", "rev-parse", "HEAD").strip()
    if publish:
        check(os.environ.get("GITHUB_REF") == f"refs/tags/{tag}", "Publishing requires the matching tag")
        check(output("git", "rev-parse", f"refs/tags/{tag}^{{commit}}").strip() == head, "Wrong checkout")
    draft = check_draft(tag, head, api(root + "/releases?per_page=100"))
    with TemporaryDirectory() as folder:
        for asset in draft["assets"]:
            with Path(folder, asset["name"]).open("xb") as dest:
                subprocess.run(["gh", "api", f"{root}/releases/assets/{asset['id']}",
                                "-H", "Accept: application/octet-stream"], stdout=dest, check=True)
        verify(tag, Path(folder))
    if publish:
        route = f"{root}/releases/{draft['id']}"
        # Re-read the draft immediately before publication to detect replaced uploads.
        current = check_draft(tag, head, [api(route)])
        check(draft["assets"] == current["assets"] or
              sorted((a["id"], a["name"], a["updated_at"]) for a in draft["assets"]) ==
              sorted((a["id"], a["name"], a["updated_at"]) for a in current["assets"]),
              "Assets changed during validation")
        check(repository_state(repo, api(root)) == destination, "Repository or visibility changed during validation")
        check(api(f"{root}/commits/{tag}")["sha"] == head, "Remote tag no longer matches this commit")
        # A draft edit that omits tag_name can replace it with a temporary name.
        result = api(route, "--method", "PATCH", "-f", f"tag_name={tag}", "-f", f"target_commitish={head}",
                     "-F", "draft=false", "-f", "make_latest=true")
        check(not result["draft"] and result["tag_name"] == tag, "Release was not published")
        print("Published", tag)
    else:
        print("Checks passed. Draft unchanged.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("tag")
    parser.add_argument("--publish", action="store_true")
    args = parser.parse_args()
    main(args.tag, args.publish)
