package com.beanit.iec61850bean;

/**
 * SvOptFlds: opciones de un bloque de control de Sampled Values (MSVCB/USVCB.optFlds y
 * LTRK.MsvcbTrk.optFlds). IEC 61850-8-1 lo define como BIT STRING de 5 bits:
 * refresh-time, reserved, sample-rate, data-set, security.
 *
 * La biblioteca iec61850bean no lo trae y rechazaba los CID de merging units (p. ej.
 * Hitachi SAM600) con "Invalid bType: SvOptFlds".
 */
public final class BdaSvOptFlds extends BdaBitString {

  public BdaSvOptFlds(ObjectReference objectReference, Fc fc, String sAddr, boolean dchg, boolean dupd) {
    super(objectReference, fc, sAddr, 5, dchg, dupd);
    // iec61850bean no tiene un BdaType de bit-string genérico: se usa el de OptFlds (mismo
    // tipo MMS). Las vistas y el exportador lo reconocen por la clase y escriben SvOptFlds.
    basicType = BdaType.OPTFLDS;
    setDefault();
  }

  @Override
  public BdaSvOptFlds copy() {
    BdaSvOptFlds copy = new BdaSvOptFlds(objectReference, fc, sAddr, dchg, dupd);
    copy.setValue(getValue().clone());
    if (mirror == null) {
      copy.mirror = this;
    } else {
      copy.mirror = mirror;
    }
    return copy;
  }
}
