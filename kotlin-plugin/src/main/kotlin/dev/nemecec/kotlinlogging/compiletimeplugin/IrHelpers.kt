package dev.nemecec.kotlinlogging.compiletimeplugin

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.ir.UNDEFINED_OFFSET
import org.jetbrains.kotlin.ir.declarations.IrConstructor
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrEnumEntry
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrGetEnumValue
import org.jetbrains.kotlin.ir.expressions.impl.IrConstructorCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetEnumValueImpl
import org.jetbrains.kotlin.ir.symbols.impl.IrSimpleFunctionSymbolImpl
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.name.SpecialNames

internal fun IrConstructor.toIrConstructorCall(): IrConstructorCall =
  IrConstructorCallImpl(
    startOffset = UNDEFINED_OFFSET,
    endOffset = UNDEFINED_OFFSET,
    type = returnType,
    symbol = symbol,
    typeArgumentsCount = 0,
    constructorTypeArgumentsCount = 0,
  )

internal fun IrType.toIrGetEnumValue(enumEntry: IrEnumEntry): IrGetEnumValue =
  IrGetEnumValueImpl(
    startOffset = enumEntry.startOffset,
    endOffset = enumEntry.endOffset,
    type = this,
    symbol = enumEntry.symbol,
  )

internal fun IrPluginContext.createLambdaIrSimpleFunction(
  block: IrSimpleFunction.() -> Unit
): IrSimpleFunction =
  irFactory
    .createSimpleFunction(
      startOffset = UNDEFINED_OFFSET,
      endOffset = UNDEFINED_OFFSET,
      origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA,
      name = SpecialNames.ANONYMOUS,
      visibility = DescriptorVisibilities.LOCAL,
      isInline = false,
      isExpect = false,
      returnType = irBuiltIns.nothingType,
      modality = Modality.FINAL,
      symbol = IrSimpleFunctionSymbolImpl(),
      isTailrec = false,
      isSuspend = false,
      isOperator = false,
      isInfix = false,
    )
    .apply(block)
