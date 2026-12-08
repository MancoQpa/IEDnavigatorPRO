package com.iednavigator;

import java.io.File;
import java.lang.reflect.Method;
import java.util.Arrays;

/**
 * La trama GOOSE lleva gocbRef y datSet con el nombre del IED delante (IEC 61850-8-1):
 * "TESTIEDLD0/LLN0$GO$gcb1", no "LD0/LLN0$GO$gcb1". Un IED real compara esas referencias con su
 * suscripcion y descarta la trama si no coinciden (2026-12-06, un rele no aceptaba el interruptor
 * virtual). Y el campo t es la hora del ultimo cambio de estado: se repite en las retransmisiones.
 */
public class TestGocbRefTrama {
    static int fallas = 0;
    static void ok(boolean c, String m) { System.out.println((c ? "OK    " : "FALLA ") + m); if (!c) fallas++; }

    public static void main(String[] a) throws Exception {
        SclFileProcessor.SclParsingResult r =
                SclFileProcessor.parseFirstIED(new File("test/test_ied.cid"), s -> {});
        SclGoCB g = r.goCBs.stream().filter(x -> "gcb1".equals(x.cbName)).findFirst().orElse(null);
        ok(g != null, "el SCL de prueba tiene gcb1");
        ok("TESTIEDLD0".equals(g.ldName), "ldName = nombre del IED + inst: " + g.ldName);
        ok("TESTIEDLD0/LLN0$GO$gcb1".equals(g.gocbRef()), "gocbRef: " + g.gocbRef());
        ok("TESTIEDLD0/LLN0$dsGoose".equals(g.datSetRef()), "datSet: " + g.datSetRef());
        ok(g.gocbRef().equals(GoosePanel.gocbRefDe(g)), "la ventana muestra lo mismo que viaja");

        GoosePublisher pub = GooseModelSync.configurePublisher(g, 0, r.dataSets);
        ok("TESTIEDLD0/LLN0$GO$gcb1".equals(pub.getGocbRef()), "el publicador usa el gocbRef completo");
        ok("TESTIEDLD0/LLN0$dsGoose".equals(pub.getDatSet()), "el publicador usa el datSet completo");

        // ldName explicito en el LDevice gana sobre IED+inst
        javax.xml.parsers.DocumentBuilder db = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder();
        org.w3c.dom.Document d = db.parse(new java.io.ByteArrayInputStream(
                "<SCL><IED name=\"X\"><AccessPoint><Server><LDevice inst=\"LD0\" ldName=\"OTRO\"/></Server></AccessPoint></IED></SCL>".getBytes()));
        ok("OTRO".equals(SclGoCB.nombreLd((org.w3c.dom.Element) d.getElementsByTagName("LDevice").item(0))), "ldName del LDevice");

        // t: igual en dos tramas sin cambio; distinto tras publishStateChange
        Method pdu = GoosePublisher.class.getDeclaredMethod("buildGoosePdu");
        pdu.setAccessible(true);
        byte[] t1 = campoT((byte[]) pdu.invoke(pub));
        Thread.sleep(30);
        byte[] t2 = campoT((byte[]) pdu.invoke(pub));
        ok(t1 != null && Arrays.equals(t1, t2), "t se repite en las retransmisiones");
        Thread.sleep(30);
        try { pub.publishStateChange(); } catch (Throwable e) { /* sin placa: la trama no sale, el t igual cambia */ }
        byte[] t3 = campoT((byte[]) pdu.invoke(pub));
        ok(!Arrays.equals(t2, t3), "t cambia con el cambio de estado");

        System.out.println(fallas == 0 ? "TODO OK" : fallas + " FALLAS");
        System.exit(fallas == 0 ? 0 : 1);
    }

    /** Valor del tag 0x84 (t) del primer nivel del goosePdu. */
    static byte[] campoT(byte[] p) {
        int i = 1;
        i += (p[i] & 0x80) != 0 ? 1 + (p[i] & 0x7F) : 1;   // largo del 0x61
        while (i < p.length) {
            int tag = p[i] & 0xFF, len = p[i + 1] & 0xFF, h = 2;
            if ((len & 0x80) != 0) { int n = len & 0x7F; len = 0; for (int k = 0; k < n; k++) len = (len << 8) | (p[i + 2 + k] & 0xFF); h += n; }
            if (tag == 0x84) return Arrays.copyOfRange(p, i + h, i + h + len);
            i += h + len;
        }
        return null;
    }
}
