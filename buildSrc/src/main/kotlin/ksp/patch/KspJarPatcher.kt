package ksp.patch

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import java.io.FileOutputStream
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.zip.ZipEntry

object KspJarPatcher {

    const val PATCH_VERSION = "shaft-ksp-patch-v4"
    private const val TARGET_ENTRY = "ksp/com/google/devtools/ksp/common/IncrementalContextBase.class"
    private const val TARGET_OWNER = "ksp/com/google/devtools/ksp/common/IncrementalContextBase"
    private const val PATCH_PKG_PREFIX = "ksp/patch/"
    private const val PATCHER_PREFIX = "ksp/patch/KspJarPatcher"

    @JvmStatic
    @Synchronized
    fun ensurePatchedAaJar(originalJar: File, patchedJar: File): File {
        val stampFile = File(patchedJar.parentFile, "${patchedJar.name}.stamp")
        val expectedStamp = "$PATCH_VERSION|${originalJar.length()}|${originalJar.lastModified()}"
        if (patchedJar.isFile && stampFile.isFile && stampFile.readText() == expectedStamp) {
            return patchedJar
        }

        patchedJar.parentFile?.mkdirs()
        val tmpJar = File(patchedJar.parentFile, "${patchedJar.name}.tmp")
        val hookClasses = collectHookClasses()
        require(hookClasses.isNotEmpty()) {
            "Unable to locate compiled ksp.patch hook classes from buildSrc."
        }

        JarFile(originalJar).use { srcJar ->
            JarOutputStream(FileOutputStream(tmpJar).buffered(1 shl 20)).use { out ->
                val entries = srcJar.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val name = entry.name
                    if (name == TARGET_ENTRY) {
                        val originalBytes = srcJar.getInputStream(entry).use { it.readBytes() }
                        val patchedBytes = patchIncrementalContextBase(originalBytes)
                        out.putNextEntry(ZipEntry(name))
                        out.write(patchedBytes)
                        out.closeEntry()
                    } else if (name.startsWith(PATCH_PKG_PREFIX) && !name.startsWith(PATCHER_PREFIX)) {
                        // Replace if re-patching an already patched jar.
                        continue
                    } else {
                        val copyEntry = JarEntry(name)
                        out.putNextEntry(copyEntry)
                        if (!entry.isDirectory) {
                            srcJar.getInputStream(entry).use { it.copyTo(out) }
                        }
                        out.closeEntry()
                    }
                }
                for ((entryName, bytes) in hookClasses) {
                    out.putNextEntry(ZipEntry(entryName))
                    out.write(bytes)
                    out.closeEntry()
                }
            }
        }

        if (patchedJar.exists()) {
            patchedJar.delete()
        }
        check(tmpJar.renameTo(patchedJar)) {
            "Failed to move $tmpJar to $patchedJar"
        }
        stampFile.writeText(expectedStamp)
        return patchedJar
    }

    private fun patchIncrementalContextBase(classBytes: ByteArray): ByteArray {
        val reader = ClassReader(classBytes)
        val writer = ClassWriter(reader, ClassWriter.COMPUTE_MAXS)
        val visitor = object : ClassVisitor(Opcodes.ASM9, writer) {
            override fun visitMethod(
                access: Int,
                name: String?,
                descriptor: String?,
                signature: String?,
                exceptions: Array<out String>?,
            ): MethodVisitor {
                val mv = super.visitMethod(access, name, descriptor, signature, exceptions)
                if (name == "<init>") {
                    return object : MethodVisitor(Opcodes.ASM9, mv) {
                        override fun visitFieldInsn(
                            opcode: Int,
                            owner: String?,
                            fieldName: String?,
                            fieldDesc: String?,
                        ) {
                            if (opcode == Opcodes.PUTFIELD &&
                                owner == TARGET_OWNER &&
                                fieldName == "knownModified" &&
                                fieldDesc == "Ljava/util/List;"
                            ) {
                                // Stack: [this, knownModified]
                                mv.visitVarInsn(Opcodes.ASTORE, 6)
                                mv.visitVarInsn(Opcodes.ALOAD, 1) // anyChangesWildcard
                                mv.visitVarInsn(Opcodes.ALOAD, 3) // baseDir
                                mv.visitVarInsn(Opcodes.ALOAD, 4) // cachesDir
                                mv.visitVarInsn(Opcodes.ALOAD, 6) // knownModified
                                mv.visitVarInsn(Opcodes.ALOAD, 7) // knownRemoved
                                mv.visitVarInsn(Opcodes.ALOAD, 8) // changedClasses
                                mv.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    "ksp/patch/ShaftKspIncrementalHook",
                                    "filterKnownModified",
                                    "(Ljava/io/File;Ljava/io/File;Ljava/io/File;Ljava/util/List;Ljava/util/List;Ljava/util/List;)Ljava/util/List;",
                                    false,
                                )
                                mv.visitInsn(Opcodes.DUP)
                                mv.visitVarInsn(Opcodes.ASTORE, 6)
                            } else if (opcode == Opcodes.PUTFIELD &&
                                owner == TARGET_OWNER &&
                                fieldName == "changedClasses" &&
                                fieldDesc == "Ljava/util/List;"
                            ) {
                                // Stack: [this, changedClasses]
                                mv.visitVarInsn(Opcodes.ASTORE, 8)
                                mv.visitVarInsn(Opcodes.ALOAD, 4) // cachesDir
                                mv.visitVarInsn(Opcodes.ALOAD, 8) // changedClasses
                                mv.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    "ksp/patch/ShaftKspIncrementalHook",
                                    "filterChangedClasses",
                                    "(Ljava/io/File;Ljava/util/List;)Ljava/util/List;",
                                    false,
                                )
                                mv.visitInsn(Opcodes.DUP)
                                mv.visitVarInsn(Opcodes.ASTORE, 8)
                            }
                            super.visitFieldInsn(opcode, owner, fieldName, fieldDesc)
                        }
                    }
                }
                return mv
            }
        }
        reader.accept(visitor, 0)
        return writer.toByteArray()
    }

    private fun collectHookClasses(): Map<String, ByteArray> {
        val codeSource = KspJarPatcher::class.java.protectionDomain.codeSource.location.toURI()
        val location = File(codeSource)
        val result = LinkedHashMap<String, ByteArray>()
        if (location.isDirectory) {
            val pkgDir = File(location, "ksp/patch")
            pkgDir.listFiles()?.forEach { file ->
                if (file.isFile && file.name.endsWith(".class") && !file.name.startsWith("KspJarPatcher")) {
                    result["ksp/patch/${file.name}"] = file.readBytes()
                }
            }
        } else if (location.isFile) {
            JarFile(location).use { jar ->
                val entries = jar.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (!entry.isDirectory && entry.name.endsWith(".class") &&
                        entry.name.startsWith(PATCH_PKG_PREFIX) && !entry.name.startsWith(PATCHER_PREFIX)
                    ) {
                        result[entry.name] = jar.getInputStream(entry).use { it.readBytes() }
                    }
                }
            }
        }
        return result
    }
}
