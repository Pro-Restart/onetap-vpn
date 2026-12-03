"""Isolate the Go runtime in a writable copy of the pinned x/mobile sources."""

import sys
from pathlib import Path


def replace(root, path, old, new, count=1):
    source = root / path
    text = source.read_text(encoding="utf-8")
    if text.count(old) != count:
        raise SystemExit(f"Unexpected x/mobile generator source in {path}: {old}")
    source.write_text(text.replace(old, new), encoding="utf-8")


root = Path(sys.argv[1])
package = "com.onetapvpn.mihomo.go"
jni_prefix = "Java_" + package.replace(".", "_") + "_"
package_path = package.replace(".", "/")

replace(root, "bind/genjava.go", 'return "go"', f'return "{package}"')
replace(root, "bind/genjava.go", "import go.Seq;", f"import {package}.Seq;")
replace(root, "cmd/gobind/gen.go", 'filepath.Join("java", "go", javaFile)',
        f'filepath.Join("java", "{package_path}", javaFile)')
replace(root, "bind/java/Seq.java", "package go;", f"package {package};")
replace(root, "bind/java/Seq.java", "import go.Universe;", f"import {package}.Universe;")
replace(root, "bind/java/Seq.java", 'loadLibrary("gojni")', 'loadLibrary("mihomo_gojni")')
replace(root, "bind/java/context_android.c", "Java_go_Seq_", jni_prefix + "Seq_")
replace(root, "bind/java/seq_android.c.support", "Java_go_Seq_", jni_prefix + "Seq_", count=3)
replace(root, "bind/java/seq_android.c.support", "go/Seq", package_path + "/Seq", count=3)
replace(root, "cmd/gomobile/bind_androidapp.go", '"libgojni.so"', '"libmihomo_gojni.so"')
replace(root, "cmd/gomobile/bind_androidapp.go", '"/libgojni.so"', '"/libmihomo_gojni.so"')
