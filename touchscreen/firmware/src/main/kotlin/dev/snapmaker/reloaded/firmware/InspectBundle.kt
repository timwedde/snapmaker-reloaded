package dev.snapmaker.reloaded.firmware

import java.nio.file.Paths

fun main(args: Array<String>) {
    require(args.size == 1) { "Pass one local firmware bundle path" }
    val bundle = FirmwareBundleReader.inspect(Paths.get(args.single()))
    println("${bundle.version}: ${bundle.length} bytes, flags=${bundle.flags}")
    bundle.payloads.forEach { payload ->
        println("type=${payload.entry.type} kind=${payload.entry.kind} offset=${payload.entry.offset} bytes=${payload.entry.length} sha256=${payload.sha256}")
        payload.controller?.let { println("  A400 controller ${it.version}: checksum valid, runAddress=0x${it.runAddress.toString(16)}") }
        if (payload.apkZipHeader) println("  ZIP header present; APK signature/installability not checked")
    }
}
