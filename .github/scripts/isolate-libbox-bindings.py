"""Namespace the Android bindings and runtime in pinned, public upstream sources."""

import sys
from pathlib import Path


def replace(path, old, new):
    content = path.read_text(encoding="utf-8")
    if old not in content:
        raise SystemExit(f"Expected upstream text missing in {path}: {old}")
    path.write_text(content.replace(old, new), encoding="utf-8")


gomobile, singbox = map(Path, sys.argv[1:])
prefix = "com.onetapvpn.singbox"
runtime = f"{prefix}.go"
runtime_path = runtime.replace(".", "/")
jni_prefix = runtime.replace(".", "_")

# -javapkg covers named Go packages. The nil package is the Go runtime universe.
replace(singbox / "cmd/internal/build_libbox/main.go", "-javapkg=io.nekohasekai", f"-javapkg={prefix}")
replace(gomobile / "bind/genjava.go", 'return "go"', f'return "{runtime}"')
replace(gomobile / "bind/genjava.go", "import go.Seq;", f"import {runtime}.Seq;")
replace(gomobile / "bind/java/Seq.java", "package go;", f"package {runtime};")
replace(gomobile / "bind/java/Seq.java", "import go.Universe;", f"import {runtime}.Universe;")
replace(gomobile / "cmd/gobind/gen.go", 'filepath.Join("java", "go", javaFile)',
        f'filepath.Join("java", "{runtime_path}", javaFile)')

# The support templates embed both JNI exports and JVM class descriptors.
jni = gomobile / "bind/java/seq_android.c.support"
replace(jni, "Java_go_Seq_", f"Java_{jni_prefix}_Seq_")
replace(jni, "go/Seq", f"{runtime_path}/Seq")
replace(gomobile / "bind/java/context_android.c", "Java_go_Seq_", f"Java_{jni_prefix}_Seq_")
replace(gomobile / "bind/java/seq_android.h", '"go/Seq"', f'"{runtime_path}/Seq"')
replace(gomobile / "cmd/gomobile/bind_androidapp.go", "-keep class go.**", f"-keep class {runtime}.**")
