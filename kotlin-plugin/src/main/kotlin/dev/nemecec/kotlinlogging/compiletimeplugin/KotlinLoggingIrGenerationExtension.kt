package dev.nemecec.kotlinlogging.compiletimeplugin

import org.jetbrains.kotlin.backend.common.FileLoweringPass
import org.jetbrains.kotlin.backend.common.IrElementTransformerVoidWithContext
import org.jetbrains.kotlin.backend.common.extensions.DeclarationFinder
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.config.IrVerificationMode
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.UNDEFINED_OFFSET
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irInt
import org.jetbrains.kotlin.ir.builders.irString
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrDeclaration
import org.jetbrains.kotlin.ir.declarations.IrDeclarationBase
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrDeclarationParent
import org.jetbrains.kotlin.ir.declarations.IrEnumEntry
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionAccessExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.expressions.IrMemberAccessExpression
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.impl.IrFunctionExpressionImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetValueImpl
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.IrSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.symbols.impl.IrValueParameterSymbolImpl
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classOrFail
import org.jetbrains.kotlin.ir.types.classifierOrFail
import org.jetbrains.kotlin.ir.types.createType
import org.jetbrains.kotlin.ir.types.defaultType
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.dump
import org.jetbrains.kotlin.ir.util.dumpKotlinLike
import org.jetbrains.kotlin.ir.util.functions
import org.jetbrains.kotlin.ir.util.getPropertySetter
import org.jetbrains.kotlin.ir.util.isEnumClass
import org.jetbrains.kotlin.ir.util.kotlinFqName
import org.jetbrains.kotlin.ir.util.primaryConstructor
import org.jetbrains.kotlin.ir.util.statements
import org.jetbrains.kotlin.ir.validation.IrValidatorConfig
import org.jetbrains.kotlin.ir.validation.validateIr
import org.jetbrains.kotlin.ir.validation.withBasicChecks
import org.jetbrains.kotlin.ir.visitors.*
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

internal val IrFunction.regularParameters
  get() = parameters.filter { it.kind == IrParameterKind.Regular }

@OptIn(UnsafeDuringIrConstructionAPI::class)
internal fun <T : IrSymbol> IrMemberAccessExpression<T>.setRegularArgument(
  regularIndex: Int,
  value: IrExpression?,
) {
  val argumentIndex = (symbol.owner as IrFunction).regularParameters[regularIndex].indexInParameters
  arguments[argumentIndex] = value
}

@OptIn(UnsafeDuringIrConstructionAPI::class)
internal fun IrFunctionAccessExpression.getRegularArgument(regularIndex: Int) =
  arguments[symbol.owner.regularParameters[regularIndex].indexInParameters]

@OptIn(UnsafeDuringIrConstructionAPI::class)
internal val IrCall.regularArguments
  get() = symbol.owner.regularParameters.map { parameter -> arguments[parameter.indexInParameters] }

private val IrSimpleFunction.extensionReceiverValueParameter
  get() = parameters.firstOrNull({ it.kind == IrParameterKind.ExtensionReceiver })

@OptIn(UnsafeDuringIrConstructionAPI::class)
internal fun IrFunctionAccessExpression.insertExtensionReceiver(value: IrExpression?) {
  val parameter = symbol.owner.parameters.first { it.kind == IrParameterKind.ExtensionReceiver }
  arguments[parameter.indexInParameters] = value
}

private const val PACKAGE_NAME = "io.github.oshai.kotlinlogging"
private const val PACKAGE_NAME_INTERNAL = "io.github.oshai.kotlinlogging.internal"

class KotlinLoggingIrGenerationExtension(
  private val messageCollector: MessageCollector,
  private val config: KotlinLoggingPluginConfig,
  private val loggingApiVersion: String?,
) : IrGenerationExtension {
  override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
    messageCollector.report(CompilerMessageSeverity.INFO, "Plugin config: $config")
    if (!config.disableAll) {
      val firstFile = moduleFragment.files.firstOrNull() ?: return
      if (!pluginContext.finderForSource(firstFile).kotlinLoggingIsAvailable()) {
        messageCollector.report(
          severity = CompilerMessageSeverity.WARNING,
          message =
            "Kotlin-logging compile-time plugin failed. " +
              "Please make sure that the kotlin-logging library is on the classpath " +
              "or remove the plugin from the build.",
        )
        return
      }
      for (file in moduleFragment.files) {
        AccessorCallTransformer(
            config,
            loggingApiVersion,
            SourceFile(file),
            pluginContext,
            pluginContext.finderForSource(file),
            messageCollector,
          )
          .runOnFileInOrder(file)
        try {
          val hasValidationErrors =
            validateIr(
              file,
              pluginContext.irBuiltIns,
              IrValidatorConfig().withBasicChecks(),
              pluginContext.diagnosticReporter,
              IrVerificationMode.ERROR,
              "KotlinLoggingIrGenerationExtension",
            )
          if (hasValidationErrors) {
            messageCollector.report(
              CompilerMessageSeverity.ERROR,
              "IR validation failed for ${file.fileEntry.name}",
            )
          }
        } catch (e: Exception) {
          messageCollector.report(
            CompilerMessageSeverity.ERROR,
            "IR validation failed: ${e.message ?: e.toString()}",
          )
        }
      }
    }
  }

  private fun DeclarationFinder.kotlinLoggingIsAvailable() =
    findClass(ClassId(FqName(PACKAGE_NAME), Name.identifier("Level"))) != null

  class TypesHelper(val context: IrPluginContext, finder: DeclarationFinder) {

    val atMethodName = Name.identifier("at")
    val extensionReceiverParameterName = Name.identifier("\$this\$at")

    val levelClassSymbol =
      finder.findClass(ClassId(FqName(PACKAGE_NAME), Name.identifier("Level")))!!
    val markerClassSymbol =
      finder.findClass(ClassId(FqName(PACKAGE_NAME), Name.identifier("Marker")))!!
    val markerType = markerClassSymbol.defaultType
    val throwableType = context.irBuiltIns.throwableType

    val function1Class = context.irBuiltIns.functionN(1)
    val unitType = context.irBuiltIns.unitType
    val eventBuilderClassSymbol =
      finder.findClass(ClassId(FqName(PACKAGE_NAME), Name.identifier("KLoggingEventBuilder")))!!
    val eventBuilderLambdaType =
      function1Class.typeWith(eventBuilderClassSymbol.defaultType, unitType)
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    val setMessageFunction = eventBuilderClassSymbol.owner.getPropertySetter("message")!!
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    val setCauseFunction = eventBuilderClassSymbol.owner.getPropertySetter("cause")!!
    val internalCompilerDataClassSymbol =
      finder.findClass(
        ClassId(
          FqName(PACKAGE_NAME),
          FqName("KLoggingEventBuilder.InternalCompilerData"),
          isLocal = false,
        )
      )!!
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    val setHiddenInternalCompilerDataFunction =
      finder
        .findFunctions(
          CallableId(
            packageName = FqName(PACKAGE_NAME_INTERNAL),
            Name.identifier("hiddenInternalCompilerData"),
          )
        )
        .single {
          it.owner.extensionReceiverValueParameter?.type?.classifierOrFail ==
            eventBuilderClassSymbol.defaultType.classifierOrFail &&
            it.owner.regularParameters.first().type.classifierOrFail ==
              internalCompilerDataClassSymbol.defaultType.classifierOrFail
        }
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    val internalCompilerDataConstructor = internalCompilerDataClassSymbol.owner.primaryConstructor!!

    val function0Class = context.irBuiltIns.functionN(0)
    val anyType = context.irBuiltIns.anyType
    val messageBuilderLambdaType = function0Class.typeWith(anyType)
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    val toStringFunctionSymbol =
      finder
        .findFunctions(
          CallableId(
            packageName = FqName(PACKAGE_NAME_INTERNAL),
            Name.identifier("hiddenToStringSafe"),
          )
        )
        .single {
          it.owner.extensionReceiverValueParameter?.type?.classifierOrFail ==
            messageBuilderLambdaType.classifierOrFail
        }
    val kLoggerClassSymbol =
      finder.findClass(ClassId(FqName(PACKAGE_NAME), Name.identifier("KLogger")))!!
  }

  class AccessorCallTransformer(
    private val config: KotlinLoggingPluginConfig,
    private val loggingApiVersion: String?,
    private val sourceFile: SourceFile,
    private val context: IrPluginContext,
    private val finder: DeclarationFinder,
    private val messageCollector: MessageCollector,
  ) : IrElementTransformerVoidWithContext(), FileLoweringPass {

    private val typesHelper = TypesHelper(context, finder)

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    fun findKLoggerExtensionFunction(
      originalFunctionName: String,
      extraFilter: (IrFunction) -> Boolean = { _ -> true },
    ): IrSimpleFunctionSymbol {
      val overloadedFunctionName = "${originalFunctionName}WithCompilerData"
      return finder
        .findFunctions(
          CallableId(
            packageName = FqName(PACKAGE_NAME_INTERNAL),
            Name.identifier(overloadedFunctionName),
          )
        )
        .single {
          it.owner.extensionReceiverValueParameter?.type?.classifierOrFail ==
            typesHelper.kLoggerClassSymbol.defaultType.classifierOrFail &&
            extraFilter.invoke(it.owner)
        }
    }

    override fun lower(irFile: IrFile) {
      irFile.transformChildrenVoid()
    }

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    override fun visitCall(expression: IrCall): IrExpression {
      try {
        expression.symbol.owner.parent.let {
          if (it.kotlinFqName == FqName("io.github.oshai.kotlinlogging.KLogger")) {
            return handleKLoggerFunction(expression)
          }
        }
        return super.visitCall(expression)
      } catch (e: Exception) {
        messageCollector.report(
          severity = CompilerMessageSeverity.ERROR,
          location = sourceFile.getCompilerMessageLocation(expression),
          message =
            """Kotlin-logging IR plugin failed.
          Please report to https://github.com/nemecec/kotlin-logging-compile-time-plugin/issues and include the below information.
          ### Start of debug information ###
          Error: ${e.message}
          Plugin version: ${getVersion(KotlinLoggingIrGenerationExtension::class.java)}
          Kotlin version: ${getVersion(IrGenerationExtension::class.java)}
          Kotlin-logging version: $loggingApiVersion
          Plugin config: $config
          Expression source code: ${sourceFile.getText(expression)}
          Expression Kotlin-like dump: ${expression.dumpKotlinLike()}
          Expression raw dump: ${expression.dump()}
          ${e.stackTraceToString()}
          ### End of debug information ###
          """
              .trimIndent(),
        )
        throw e
      }
    }

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun handleKLoggerFunction(expression: IrCall): IrExpression {
      val newExpr =
        when (expression.symbol.owner.name.asString()) {
          "trace",
          "debug",
          "info",
          "warn",
          "error" -> {
            val (newStatement, messageTemplate) = createAtStatementFromSimpleLoggingCall(expression)
            injectCompilerOptionsIntoAtStatement(
              expression,
              newStatement,
              collectCompilerData(expression, messageTemplate),
            )
            newStatement
          }
          "at",
          "atTrace",
          "atDebug",
          "atInfo",
          "atWarn",
          "atError" -> {
            val messageTemplate = collectMessageTemplateFromAtStatement(expression)
            injectCompilerOptionsIntoAtStatement(
              expression,
              expression,
              collectCompilerData(expression, messageTemplate),
            )
            expression
          }
          "entry",
          "exit" -> {
            if (!config.disableTransformingEntryExitApi) {
              createOverloadedFunctionCall(expression)
            } else {
              return super.visitCall(expression)
            }
          }
          "throwing",
          "catching" -> {
            if (!config.disableTransformingThrowingCatchingApi) {
              createOverloadedFunctionCall(expression)
            } else {
              super.visitCall(expression)
            }
          }
          else -> {
            return super.visitCall(expression)
          }
        }
      return newExpr
    }

    private fun collectCompilerData(expression: IrCall, messageTemplate: String) =
      if (config.disableCollectingCallSiteInformation) {
        KLoggingCallCompilerData(messageTemplate = messageTemplate)
      } else {
        KLoggingCallCompilerData(
          messageTemplate = messageTemplate,
          className = getCurrentClassName() ?: sourceFile.defaultClassName(),
          methodName = currentDeclarationParent?.kotlinFqName?.shortName()?.asString(),
          lineNumber =
            sourceFile.getSourceRangeInfo(expression).startLineNumber +
              1, // somehow, the line numbers are off by one in tests
          fileName = sourceFile.fileName(),
        )
      }

    private fun getCurrentClassName(): String? {
      val currentClass = currentClass
      if (currentClass != null && currentClass.irElement is IrClass) {
        return (currentClass.irElement as IrClass).kotlinFqName.asString()
      }
      return null
    }

    data class KLoggingCallCompilerData(
      val messageTemplate: String? = null,
      val className: String? = null,
      val methodName: String? = null,
      val lineNumber: Int? = null,
      val fileName: String? = null,
    )

    private fun makeCompilerDataConstructorCall(
      compilerData: KLoggingCallCompilerData,
      builder: DeclarationIrBuilder,
    ): IrConstructorCall {
      return typesHelper.internalCompilerDataConstructor.toIrConstructorCall().apply {
        setRegularArgument(0, compilerData.messageTemplate?.let { builder.irString(it) })
        setRegularArgument(1, compilerData.className?.let { builder.irString(it) })
        setRegularArgument(2, compilerData.methodName?.let { builder.irString(it) })
        setRegularArgument(3, compilerData.lineNumber?.let { builder.irInt(it) })
        setRegularArgument(4, compilerData.fileName?.let { builder.irString(it) })
      }
    }

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun collectMessageTemplateFromAtStatement(atCall: IrCall): String {
      val function = atCall.symbol.owner
      var messageExpression: IrExpression? = null
      function.regularParameters.forEachIndexed { index, parameter ->
        if (
          parameter.type.classifierOrFail == typesHelper.eventBuilderLambdaType.classifierOrFail
        ) {
          val eventBuilderLambdaArgument = atCall.getRegularArgument(index) as IrFunctionExpression
          val eventBuilderLambdaBody = eventBuilderLambdaArgument.function.body!!
          eventBuilderLambdaBody.statements.forEach { statement ->
            if (statement is IrCall && statement.symbol == typesHelper.setMessageFunction) {
              messageExpression = statement.getRegularArgument(0)
            }
          }
        }
      }
      if (messageExpression == null) {
        val atCallSource = sourceFile.getText(atCall)
        throw IllegalStateException(
          "Unable to find message expression in statement lambda: $atCallSource\n ${atCall.dumpKotlinLike()}\n ${atCall.dump()}"
        )
      }
      return sourceFile.getText(messageExpression)
    }

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun injectCompilerOptionsIntoAtStatement(
      originalLogExpression: IrCall,
      atCall: IrCall,
      compilerData: KLoggingCallCompilerData,
    ) {
      val symbol = currentScope!!.scope.scopeOwnerSymbol
      val builder =
        DeclarationIrBuilder(
          context,
          symbol,
          originalLogExpression.startOffset,
          originalLogExpression.endOffset,
        )
      val eventBuilderLambdaArgument = atCall.arguments.last() as IrFunctionExpression
      val eventBuilderLambdaBody = eventBuilderLambdaArgument.function.body!! as IrBlockBody
      eventBuilderLambdaBody.statements.add(
        0,
        builder.irCall(typesHelper.setHiddenInternalCompilerDataFunction.owner).apply {
          insertExtensionReceiver(
            IrGetValueImpl(
              startOffset = UNDEFINED_OFFSET,
              endOffset = UNDEFINED_OFFSET,
              symbol = eventBuilderLambdaArgument.function.extensionReceiverValueParameter!!.symbol,
            )
          )
          setRegularArgument(0, makeCompilerDataConstructorCall(compilerData, builder))
        },
      )
    }

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun createOverloadedFunctionCall(originalLogExpression: IrCall): IrExpression {
      val symbol = currentScope!!.scope.scopeOwnerSymbol
      val builder =
        DeclarationIrBuilder(
          context,
          symbol,
          originalLogExpression.startOffset,
          originalLogExpression.endOffset,
        )
      val originalFunction = originalLogExpression.symbol.owner
      val functionName = originalFunction.name.toString()
      val overloadedFunction =
        findKLoggerExtensionFunction(functionName) {
          it.regularParameters.size == originalFunction.regularParameters.size + 1 &&
            it.regularParameters.first().type.classifierOrFail ==
              typesHelper.internalCompilerDataClassSymbol.defaultType.classifierOrFail
        }
      val firstArgument =
        if (originalLogExpression.regularArguments.isNotEmpty()) {
          originalLogExpression.getRegularArgument(0)
        } else {
          null
        }
      val compilerData =
        collectCompilerData(
          originalLogExpression,
          functionName +
            (if (firstArgument != null) "(${sourceFile.getText(firstArgument)})" else ""),
        )
      return builder.irCall(overloadedFunction).apply {
        insertExtensionReceiver(originalLogExpression.dispatchReceiver)
        setRegularArgument(0, makeCompilerDataConstructorCall(compilerData, builder))
        originalLogExpression.regularArguments.forEachIndexed { index, exp ->
          setRegularArgument(index + 1, exp)
        }
      }
    }

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun createAtStatementFromSimpleLoggingCall(
      originalLogExpression: IrCall
    ): Pair<IrCall, String> {
      val symbol = currentScope!!.scope.scopeOwnerSymbol
      val builder =
        DeclarationIrBuilder(
          context,
          symbol,
          originalLogExpression.startOffset,
          originalLogExpression.endOffset,
        )
      val loggingCallExpressions =
        SimpleLoggingCallExpressionsBuilder(typesHelper, currentScope!!, sourceFile)
          .getExpressions(originalLogExpression)
      val loggerExpression = originalLogExpression.dispatchReceiver!!
      val atFunction =
        loggerExpression.type.classOrFail.owner.functions.single {
          it.name == typesHelper.atMethodName &&
            sameParameters(
              it.regularParameters,
              listOf(
                typesHelper.levelClassSymbol.defaultType,
                typesHelper.markerClassSymbol.createType(true, listOf()),
                typesHelper.eventBuilderLambdaType,
              ),
            )
        }
      return Pair(
        builder.irCall(atFunction).apply {
          dispatchReceiver = loggerExpression
          setRegularArgument(0, loggingCallExpressions.levelExpression)
          setRegularArgument(1, loggingCallExpressions.markerExpression)
          setRegularArgument(
            2,
            IrFunctionExpressionImpl(
              startOffset = UNDEFINED_OFFSET,
              endOffset = UNDEFINED_OFFSET,
              type = typesHelper.eventBuilderLambdaType,
              function =
                with(context) {
                  createLambdaIrSimpleFunction {
                    parameters =
                      listOf(
                        factory
                          .createValueParameter(
                            startOffset = UNDEFINED_OFFSET,
                            endOffset = UNDEFINED_OFFSET,
                            origin = IrDeclarationOrigin.DEFINED,
                            kind = IrParameterKind.ExtensionReceiver,
                            name = typesHelper.extensionReceiverParameterName,
                            type = typesHelper.eventBuilderClassSymbol.defaultType,
                            isAssignable = false,
                            symbol = IrValueParameterSymbolImpl(),
                            varargElementType = null,
                            isCrossinline = false,
                            isNoinline = false,
                            isHidden = false,
                          )
                          .apply { parent = this@createLambdaIrSimpleFunction }
                      )
                    returnType = typesHelper.unitType
                    parent = currentDeclarationParent!!
                    body =
                      irFactory.createBlockBody(UNDEFINED_OFFSET, UNDEFINED_OFFSET).apply {
                        statements.add(
                          builder.irCall(typesHelper.setMessageFunction.owner).apply {
                            dispatchReceiver =
                              IrGetValueImpl(
                                startOffset = UNDEFINED_OFFSET,
                                endOffset = UNDEFINED_OFFSET,
                                symbol = extensionReceiverValueParameter!!.symbol,
                              )
                            setRegularArgument(
                              0,
                              loggingCallExpressions.messageExpression.reassignParent(
                                currentDeclarationParent!!,
                                this@createLambdaIrSimpleFunction,
                              ),
                            )
                          }
                        )
                        if (loggingCallExpressions.causeExpression != null) {
                          statements.add(
                            builder.irCall(typesHelper.setCauseFunction.owner).apply {
                              dispatchReceiver =
                                IrGetValueImpl(
                                  startOffset = UNDEFINED_OFFSET,
                                  endOffset = UNDEFINED_OFFSET,
                                  symbol = extensionReceiverValueParameter!!.symbol,
                                )
                              setRegularArgument(
                                0,
                                loggingCallExpressions.causeExpression.reassignParent(
                                  currentDeclarationParent!!,
                                  this@createLambdaIrSimpleFunction,
                                ),
                              )
                            }
                          )
                        }
                      }
                  }
                },
              origin = IrStatementOrigin.LAMBDA,
            ),
          )
        } as IrCall,
        loggingCallExpressions.messageTemplate,
      )
    }

    private fun <T : IrElement> T.reassignParent(
      oldParent: IrDeclarationParent,
      newParent: IrDeclarationParent,
    ): T {
      if (this is IrDeclaration) {
        if (this.parent == oldParent) this.parent = newParent
      } else {
        this.acceptChildrenVoid(
          object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
              element.acceptChildrenVoid(this)
            }

            override fun visitDeclaration(declaration: IrDeclarationBase) {
              if (declaration.parent == oldParent) declaration.parent = newParent
              declaration.acceptChildrenVoid(this)
            }
          }
        )
      }
      return this
    }

    private fun sameParameters(
      valueParameters: List<IrValueParameter>,
      valueArguments: List<IrType>,
    ): Boolean {
      if (valueParameters.size != valueArguments.size) return false
      for (i in valueParameters.indices) {
        if (valueParameters[i].type.classifierOrFail != valueArguments[i].classifierOrFail)
          return false
      }
      return true
    }
  }
}

@OptIn(UnsafeDuringIrConstructionAPI::class)
fun IrClass.enumEntry(enumName: String): IrEnumEntry? =
  if (isEnumClass) {
    declarations.filterIsInstance<IrEnumEntry>().firstOrNull { enumEntry ->
      "${enumEntry.name}" == enumName
    }
  } else null

fun FileLoweringPass.runOnFileInOrder(irFile: IrFile) {
  irFile.acceptVoid(
    object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        element.acceptChildrenVoid(this)
      }

      override fun visitFile(declaration: IrFile) {
        lower(declaration)
        declaration.acceptChildrenVoid(this)
      }
    }
  )
}

fun getVersion(clazz: Class<*>): String? {
  return clazz.getPackage().implementationVersion
}
