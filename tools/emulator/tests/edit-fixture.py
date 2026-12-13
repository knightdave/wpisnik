"""Exercise the edit checks against real objects on a disposable branch."""
from pathlib import Path
import runpy
import subprocess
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


with tempfile.TemporaryDirectory() as work:
    root = Path(work)
    subprocess.run(["bash", str(tools / "mkrepo.sh"), str(root / "server")], check=True, timeout=30)
    repo = root / "server/site.git"
    site = fixture["Site"](repo, root)
    post = "src/content/post/post-12.md"
    local, shared = "public/media/tide-local.png", "public/media/tide-shared.png"
    start = site.tip()
    opened = expect("seed", start)
    expect("unchanged", opened)
    changed = expect("advance", opened)
    expect("unchanged", opened, "edit-premature")
    expect("advance", opened, "edit-premature")
    changed = expect("unrelated", changed)
    source = site.blob(opened, post)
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
