package io.bazel.kotlin.builder.tasks.jvm

import io.bazel.kotlin.builder.utils.bazelRuleKind
import io.bazel.kotlin.builder.utils.jars.JarCreator
import io.bazel.kotlin.model.JvmCompilationTask
import org.jacoco.core.instr.Instrumenter
import org.jacoco.core.runtime.OfflineInstrumentationAccessGenerator
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.Opcodes
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import kotlin.metadata.KmFunction
import kotlin.metadata.KmProperty
import kotlin.metadata.isInline
import kotlin.metadata.jvm.KotlinClassMetadata

internal fun JvmCompilationTask.createCoverageInstrumentedJar() {
  val instrumentedClassesDirectory = Paths.get(directories.coverageMetadataClasses)
  Files.createDirectories(instrumentedClassesDirectory)

  val instr = Instrumenter(OfflineInstrumentationAccessGenerator())
  val classRoots =
    listOf(directories.classes, directories.javaClasses, directories.generatedClasses)
      .map { Paths.get(it) }

  // JaCoCo instruments classes in place, so an instrumented inline function body would end up
  // in the artifact that downstream targets compile against, and kotlinc crashes generating
  // code for any call site that inlines it (illegal $jacocoData LDC / inaccessible $jacocoInit;
  // see https://github.com/bazelbuild/rules_kotlin/issues/509 and
  // https://github.com/jacoco/jacoco/issues/1856). A lambda or anonymous object declared inside
  // an inline function compiles to its own top-level-looking class (e.g.
  // `FileKt$inlineFun$1.class`) that travels with the inline function body to call sites, so the
  // whole family of classes sharing an inline-defining class's root name (everything up to the
  // first '$') must stay uninstrumented too, not just the class that literally declares the
  // inline function.
  //
  // A related but distinct case isn't covered by that exclusion. When an inlined function's
  // Kotlin lambda parameter is passed on to a Java method typed with a functional interface
  // (e.g. `ConcurrentHashMap.computeIfAbsent`'s `java.util.function.Function` — this is exactly
  // what core-logging's SlowLogger.throttle does), kotlinc can't fully erase the SAM conversion
  // away the way it does for a plain Kotlin function type, so it synthesizes an adapter class
  // directly in the *caller's* own output at every call site, named
  // `Caller$inlined$sam$i$<samInterface>$N.class`. This is a target from a completely different
  // source file than the one declaring the inline function, so `inlineDefiningRoots` (computed
  // per-target from that target's own compiled output) can never poison it — the caller doesn't
  // define an inline function itself, it only calls one defined elsewhere. Coverage runs that
  // instrument both the defining target and one of its many callers under one Bazel invocation
  // hit JaCoCo's "Cannot process instrumented class ...: Please supply original non-instrumented
  // classes" on exactly this adapter class; reproduced against three unrelated caller classes
  // across three unrelated target graphs, all calling inline members of core-logging's
  // SlowLogger/Logger. See isInlinedSamAdapter below.
  val inlineDefiningRoots = inlineDefiningRootNames(classRoots)

  classRoots.forEach {
    instrumentRecursively(instr, instrumentedClassesDirectory, it, inlineDefiningRoots)
  }

  val pathsForCoverage =
    instrumentedClassesDirectory.resolve(
      "${Paths.get(outputs.jar).fileName}-paths-for-coverage.txt",
    )
  Files.write(
    pathsForCoverage,
    inputs.javaSourcesList + inputs.kotlinSourcesList,
  )

  JarCreator(
    path = Paths.get(outputs.jar),
    normalize = true,
    verbose = false,
  ).also {
    it.addDirectory(Paths.get(directories.classes))
    it.addDirectory(Paths.get(directories.javaClasses))
    it.addDirectory(Paths.get(directories.generatedClasses))
    it.addDirectory(instrumentedClassesDirectory)
    it.setJarOwner(info.label, info.bazelRuleKind)
    it.execute()
  }
}

private fun inlineDefiningRootNames(roots: List<Path>): Set<String> {
  val poisonedRoots = mutableSetOf<String>()
  for (root in roots) {
    if (!Files.isDirectory(root)) {
      continue
    }
    val visitor =
      object : SimpleFileVisitor<Path>() {
        override fun visitFile(
          file: Path,
          attrs: BasicFileAttributes,
        ): FileVisitResult {
          if (file.toFile().extension == "class" &&
            definesInlineFunction(Files.readAllBytes(file))
          ) {
            poisonedRoots += rootClassName(root.relativize(file).toString())
          }
          return FileVisitResult.CONTINUE
        }
      }
    Files.walkFileTree(root, visitor)
  }
  return poisonedRoots
}

// kotlinc's fixed naming scheme for a SAM-conversion adapter synthesized at an inline call
// site (as opposed to `$sam$i$`, used for a SAM conversion that isn't part of inlining). See
// the call site in `instrumentRecursively` for why these can't be poisoned by root name.
private const val INLINED_SAM_ADAPTER_MARKER = "\$inlined\$sam\$i\$"

private fun isInlinedSamAdapter(fileName: String): Boolean =
  fileName.contains(INLINED_SAM_ADAPTER_MARKER)

/** The portion of a relative class file path up to (excluding) the first nested-class '$'. */
private fun rootClassName(relativeClassFilePath: String): String {
  val withoutExtension = relativeClassFilePath.removeSuffix(".class")
  val dollarIndex = withoutExtension.indexOf('$')
  return if (dollarIndex >= 0) withoutExtension.substring(0, dollarIndex) else withoutExtension
}

private fun instrumentRecursively(
  instr: Instrumenter,
  metadataDir: Path,
  root: Path,
  inlineDefiningRoots: Set<String>,
) {
  val visitor =
    object : SimpleFileVisitor<Path>() {
      override fun visitFile(
        file: Path,
        attrs: BasicFileAttributes,
      ): FileVisitResult {
        if (file.toFile().extension != "class") {
          return FileVisitResult.CONTINUE
        }

        if (rootClassName(root.relativize(file).toString()) in inlineDefiningRoots) {
          return FileVisitResult.CONTINUE
        }

        if (isInlinedSamAdapter(file.fileName.toString())) {
          return FileVisitResult.CONTINUE
        }

        val absoluteUninstrumentedCopy = Paths.get("$file.uninstrumented")
        val uninstrumentedCopy = metadataDir.resolve(root.relativize(absoluteUninstrumentedCopy))

        Files.createDirectories(uninstrumentedCopy.parent)
        Files.copy(file, uninstrumentedCopy)

        Files.newInputStream(uninstrumentedCopy).buffered().use { input ->
          Files
            .newOutputStream(file, StandardOpenOption.TRUNCATE_EXISTING)
            .buffered()
            .use { output ->
              instr.instrument(input, output, file.toString())
            }
        }

        return FileVisitResult.CONTINUE
      }
    }
  Files.walkFileTree(root, visitor)
}

private const val KOTLIN_METADATA_DESCRIPTOR = "Lkotlin/Metadata;"

private fun definesInlineFunction(classBytes: ByteArray): Boolean =
  try {
    val metadataAnnotation = readKotlinMetadataAnnotation(classBytes)
    if (metadataAnnotation == null) {
      false
    } else {
      when (val metadata = KotlinClassMetadata.readLenient(metadataAnnotation)) {
        is KotlinClassMetadata.Class -> {
          hasInlineFunction(metadata.kmClass.functions) ||
            hasInlineAccessor(metadata.kmClass.properties)
        }

        is KotlinClassMetadata.FileFacade -> {
          hasInlineFunction(metadata.kmPackage.functions) ||
            hasInlineAccessor(metadata.kmPackage.properties)
        }

        is KotlinClassMetadata.MultiFileClassPart -> {
          hasInlineFunction(metadata.kmPackage.functions) ||
            hasInlineAccessor(metadata.kmPackage.properties)
        }

        else -> {
          false
        }
      }
    }
  } catch (e: Exception) {
    // Fall back to instrumenting as before if this particular class's metadata can't be parsed.
    false
  }

private fun hasInlineFunction(functions: List<KmFunction>): Boolean = functions.any { it.isInline }

private fun hasInlineAccessor(properties: List<KmProperty>): Boolean =
  properties.any { it.getter.isInline || it.setter?.isInline == true }

/**
 * Reads the raw `@kotlin.Metadata` annotation off a compiled class file without loading the
 * class, by scanning its bytecode with ASM. Returns null for non-Kotlin (e.g. Java) classes.
 */
private fun readKotlinMetadataAnnotation(classBytes: ByteArray): Metadata? {
  var kind: Int? = null
  var metadataVersion = IntArray(0)
  var data1 = emptyArray<String>()
  var data2 = emptyArray<String>()
  var extraString = ""
  var packageName = ""
  var extraInt = 0

  val classVisitor =
    object : ClassVisitor(Opcodes.ASM9) {
      override fun visitAnnotation(
        descriptor: String,
        visible: Boolean,
      ): AnnotationVisitor? {
        if (descriptor != KOTLIN_METADATA_DESCRIPTOR) {
          return null
        }
        return object : AnnotationVisitor(Opcodes.ASM9) {
          override fun visit(
            name: String,
            value: Any,
          ) {
            // Primitive-array annotation elements (like the int[] "mv") are delivered here as a
            // single value, not via visitArray, which is only used for object-typed arrays.
            when (name) {
              "k" -> kind = value as Int
              "mv" -> metadataVersion = value as IntArray
              "xs" -> extraString = value as String
              "pn" -> packageName = value as String
              "xi" -> extraInt = value as Int
            }
          }

          override fun visitArray(name: String): AnnotationVisitor {
            val values = mutableListOf<Any>()
            return object : AnnotationVisitor(Opcodes.ASM9) {
              override fun visit(
                name: String?,
                value: Any,
              ) {
                values.add(value)
              }

              override fun visitEnd() {
                when (name) {
                  "d1" -> data1 = values.map { it as String }.toTypedArray()
                  "d2" -> data2 = values.map { it as String }.toTypedArray()
                }
              }
            }
          }
        }
      }
    }

  ClassReader(classBytes).accept(
    classVisitor,
    ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
  )

  val resolvedKind = kind ?: return null
  return Metadata(
    kind = resolvedKind,
    metadataVersion = metadataVersion,
    data1 = data1,
    data2 = data2,
    extraString = extraString,
    packageName = packageName,
    extraInt = extraInt,
  )
}
