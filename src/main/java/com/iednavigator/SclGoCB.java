package com.iednavigator;

/**
 * Extraído de IEDNavigatorApp.java — Fase 1 de refactorización.
 * Originalmente era una clase interna (private static class).
 * Ver FASE1_REPORTE.md para detalles.
 *
 * Almacena información de un GOOSE Control Block (GoCB) parseado desde un archivo SCL.
 */
public class SclGoCB {
    public String ldInst;       // Logical Device
    /**
     * Nombre completo del LD, el que va en gocbRef y datSet de la trama: el {@code ldName} del
     * LDevice si lo tiene, si no el nombre del IED seguido del {@code inst} (IEC 61850-8-1,
     * IEC 61850-7-2 §22). Null si no se conoce: entonces se usa ldInst.
     */
    public String ldName;
    public String lnClass;      // LN class (usualmente LLN0)
    public String cbName;       // Control block name
    public String appID;        // Application ID
    public String datSet;       // DataSet name
    public int confRev;         // Configuration revision
    public String macAddress;   // Destination MAC
    public String goID;         // GOOSE ID
    public int vlanId = -1;       // VLAN-ID (0-4095), -1 = no especificado
    public int vlanPriority = -1; // VLAN-PRIORITY (0-7), -1 = no especificado
    public int minTime = -1;      // MinTime en ms (retransmisión rápida), -1 = no especificado
    public int maxTime = -1;      // MaxTime en ms (heartbeat), -1 = no especificado

    /** LD con que se arman las referencias de la trama (ldName, o ldInst si no se conoce). */
    public String ldRef() {
        return ldName != null && !ldName.isEmpty() ? ldName : ldInst;
    }

    /** Referencia del GoCB tal como viaja en la trama: {@code <LD>/LLN0$GO$<cbName>}. */
    public String gocbRef() {
        return ldRef() + "/LLN0$GO$" + cbName;
    }

    /** Referencia del DataSet tal como viaja en la trama: {@code <LD>/LLN0$<datSet>}. */
    public String datSetRef() {
        return ldRef() + "/LLN0$" + (datSet != null && !datSet.isEmpty() ? datSet : "DataSet1");
    }

    /**
     * Nombre completo de un LDevice del SCL: su {@code ldName} o, si no tiene, el nombre del IED
     * que lo contiene seguido del {@code inst}.
     */
    public static String nombreLd(org.w3c.dom.Element lDevice) {
        String ldName = lDevice.getAttribute("ldName");
        if (ldName != null && !ldName.isEmpty()) return ldName;
        String inst = lDevice.getAttribute("inst");
        for (org.w3c.dom.Node p = lDevice.getParentNode(); p != null; p = p.getParentNode()) {
            if (p instanceof org.w3c.dom.Element && "IED".equals(((org.w3c.dom.Element) p).getTagName())) {
                return ((org.w3c.dom.Element) p).getAttribute("name") + inst;
            }
        }
        return null;
    }

    @Override
    public String toString() {
        return ldInst + "/" + lnClass + "." + cbName;
    }
}
