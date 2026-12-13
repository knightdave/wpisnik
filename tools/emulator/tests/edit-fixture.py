"""Exercise the edit checks against real objects on a disposable branch."""
from pathlib import Path
import runpy
import subprocess
import sys
import tempfile

tools = Path(__file__).resolve().parents[1]
fixture = runpy.run_path(str(tools / "edit-fixture.py"))


def expect(phase, parent, failure=None):
    command = ["python3", "-IB", str(tools / "edit-fixture.py"), phase, str(repo), parent]
    result = subprocess.run(command, text=True, stdout=subprocess.PIPE, timeout=30)
    answer = result.stdout.strip()
    if failure:
        if result.returncode != 1 or answer != failure:
            raise RuntimeError(f"{phase} expected {failure}, got {result.returncode} {answer}")
    elif result.returncode or answer != site.tip():
        raise RuntimeError(f"{phase} failed with {result.returncode} {answer}")
    return answer


def simulate(base, subject, write=None, remove=(), mode="100644"):
    site.git("read-tree", base)
    if write is not None:
        oid = site.git("hash-object", "-w", "--stdin", data=write).strip().decode()
        site.git("update-index", "--add", "--cacheinfo", mode, oid, post)
    for path in remove:
        site.git("update-index", "--index-info", data=("0 " + "0" * 40 + "\t" + path + "\n").encode())
    tree = site.git("write-tree").strip().decode()
    commit = site.git("-c", "user.name=Writer", "-c", "user.email=writer@example.invalid",
                      "commit-tree", tree, "-p", base, "-m", subject).strip().decode()
    site.git("update-ref", "refs/heads/main", commit, site.tip())
    return commit


def push(phase):
    parent = site.tip()
    if phase == "send":
        ferry = (b'---\ntitle: "Ferry at dawn"\ndescription: "Ferry at dawn. The harbour was quiet."\n'
                 b'publishDate: 2026-01-02T03:04:05Z\ntags: []\n---\n\nFerry at dawn. The harbour was quiet.')
        site.commit(parent, "post: Ferry at dawn", {"src/content/post/ferry-at-dawn.md": ferry})
    elif phase == "overwrite":
        original = site.blob(parent + "~~", post)
        simulate(parent, "edit: Low tide", original.replace(b'"Post 12"', b'"Low tide"'))
    elif phase == "delete":
        simulate(parent, "delete: Low tide", remove=[post, local])
    else:
        raise ValueError(phase)


with tempfile.TemporaryDirectory() as work:
    root = Path(work)
    if len(sys.argv) > 1:
        repo = Path(sys.argv[2])
    else:
        subprocess.run(["bash", str(tools / "mkrepo.sh"), str(root / "server")], check=True, timeout=30)
        repo = root / "server/site.git"
    site = fixture["Site"](repo, root)
    post = "src/content/post/post-12.md"
    local, shared = "public/media/tide-local.png", "public/media/tide-shared.png"
    if len(sys.argv) > 1:
        push(sys.argv[1])
        sys.exit(0)
    start = site.tip()
    opened = expect("seed", start)
    expect("unchanged", opened)
    changed = expect("advance", opened)
    expect("unchanged", opened, "edit-premature")
    expect("advance", opened, "edit-premature")
    changed = expect("unrelated", changed)
    source = site.blob(opened, post)
    if not source.endswith(b"\n\n![Waves](/media/tide-shared.png)\n![Pier](/media/tide-local.png)\n"):
        raise RuntimeError("expected both photos in one final paragraph")
    edited = source.replace(b'"Post 12"', b'"Low tide"')
    update, delete = "edit: Low tide", "delete: Low tide"
    merged = site.blob(changed, post).replace(b'"High water"', b'"Low tide"')
    simulate(changed, update, merged)
    expect("updated", changed, "edit-bytes")
    simulate(changed, update, edited.replace(b"Entry 12", b"Entry 13"))
    expect("updated", changed, "edit-bytes")
    simulate(changed, update, edited, mode="100755")
    expect("updated", changed, "edit-mode")
    simulate(changed, update, edited, [shared])
    expect("updated", changed, "edit-paths")
    simulate(changed, "post: Low tide", edited)
    expect("updated", changed, "edit-subject")
    good = simulate(changed, update, edited)
    expect("updated", changed)
    simulate(good, update, edited)
    expect("updated", changed, "edit-parent")
    for removals in ([post], [post, local, shared], [post, shared], [local]):
        simulate(good, delete, remove=removals)
        expect("deleted", good, "edit-paths")
    deleted = simulate(good, delete, remove=[post, local])
    expect("deleted", good)
    simulate(deleted, delete)
    expect("deleted", good, "edit-parent")
    print("Edit history, file integrity, shared and unused photos and duplicate controls passed")
