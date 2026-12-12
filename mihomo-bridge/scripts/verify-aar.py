"""Check class and native library isolation against the pinned FreeTurn AAR."""

import io
import subprocess
import sys
import tempfile
from pathlib import Path
from zipfile import ZipFile


def contents(aar):
    with ZipFile(io.BytesIO(aar.read("classes.jar"))) as classes:
        class_names = {name for name in classes.namelist() if name.endswith(".class")}
    libraries = {name for name in aar.namelist() if name.startswith("jni/") and name.endswith(".so")}
    return class_names, libraries


with ZipFile(sys.argv[1]) as mihomo, ZipFile(sys.argv[2]) as freeturn:
    classes, libraries = contents(mihomo)
    other_classes, other_libraries = contents(freeturn)
    runtime = "com/onetapvpn/mihomo/go/"
    required_classes = {runtime + name + ".class" for name in ("Seq", "Universe", "error")}
    required_classes.update(
        "com/onetapvpn/mihomo/mihomo/" + name + ".class" for name in ("Mihomo", "PlatformBridge")
    )
    expected_libraries = {
        f"jni/{abi}/libmihomo_gojni.so" for abi in ("arm64-v8a", "armeabi-v7a")
    }
    if not required_classes <= classes or any(name.startswith("go/") for name in classes):
        raise SystemExit("Mihomo AAR has missing bindings or an unisolated Java runtime")
    if libraries != expected_libraries:
        raise SystemExit("Mihomo AAR has unexpected JNI libraries or ABIs")
    if not {"jni/arm64-v8a/libgojni.so", "jni/armeabi-v7a/libgojni.so"} <= other_libraries:
        raise SystemExit("FreeTurn AAR is missing its JNI library for a supported ABI")
    if classes & other_classes or libraries & other_libraries:
        raise SystemExit("Mihomo and FreeTurn contain conflicting classes or JNI libraries")

    with tempfile.TemporaryDirectory() as temp:
        for index, name in enumerate(sorted(libraries)):
            library = Path(temp) / f"{index}.so"
            library.write_bytes(mihomo.read(name))
            symbols = subprocess.check_output(["readelf", "--dyn-syms", "--wide", library], text=True)
            for symbol in ("Seq_init", "Seq_setContext", "Universe__1init"):
                if "Java_com_onetapvpn_mihomo_go_" + symbol not in symbols:
                    raise SystemExit(f"Missing relocated JNI symbol {symbol} in {name}")
            if " Java_go_" in symbols:
                raise SystemExit(f"Unisolated JNI runtime symbol in {name}")
