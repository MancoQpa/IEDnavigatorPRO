import com.beanit.iec61850bean.*;

import java.net.InetAddress;
import java.nio.file.*;
import java.util.*;

/**
 * El cliente trae por MMS un modelo con SvOptFlds (bit-string de 5 bits).
 *
 * iec61850bean 1.9.0 solo reconocía bit-strings de 13, 10, 6 y 2 bits: retrieveModel() cortaba
 * con "Unknown data type received ....optFlds" contra una merging unit (Hitachi SAM600, su
 * LTRK.MsvcbTrk.optFlds con FC SR) o contra un servidor que sirve su CID. Corregido en la
 * clase sombreada src/main/java/com/beanit/iec61850bean/DataDefinitionResParser.java.
 *
 * Opcional: la ruta de un CID real (p. ej. el de la SAM600) como argumento; se sirve y se trae
 * el modelo completo.
 *
 * Uso:  java -cp "classes;lib\*;test" TestSvOptFldsCliente [archivo.cid]
 */
public class TestSvOptFldsCliente {

    private static int fallas = 0;

    static void chk(String titulo, boolean ok, String detalle) {
        if (!ok) fallas++;
        System.out.printf("%-58s %-30s %s%n", titulo, detalle, ok ? "OK" : "<<< FALLA");
    }

    public static void main(String[] args) throws Exception {
        Path t = Files.createTempFile("svoptflds", ".cid");
        Files.write(t, scl().getBytes("UTF-8"));
        ServerModel modelo = SclParser.parse(t.toString()).get(0);
        Files.deleteIfExists(t);

        BdaSvOptFlds enServidor = (BdaSvOptFlds) modelo.findModelNode("IEDLD0/LTRK1.MsvcbTrk.optFlds", Fc.SR);
        enServidor.setValue(new byte[] {(byte) 0xA8});   // refresh-time, sample-rate, security

        int puerto = 23110;
        ServerSap sap = new ServerSap(puerto, 0, null, modelo, null);
        sap.startListening(new ServerEventListener() {
            public List<ServiceError> write(List<BasicDataAttribute> bdas) { return null; }
            public void serverStoppedListening(ServerSap s) { }
        });

        ClientAssociation asoc = null;
        try {
            asoc = new ClientSap().associate(InetAddress.getByName("127.0.0.1"), puerto, null, OYENTE);
            ServerModel cli = null;
            String error = "";
            try { cli = asoc.retrieveModel(); } catch (ServiceError e) { error = e.getMessage(); }
            chk("retrieveModel() con un SvOptFlds", cli != null, cli != null ? "trae el modelo" : error);

            if (cli != null) {
                ModelNode n = cli.findModelNode("IEDLD0/LTRK1.MsvcbTrk.optFlds", Fc.SR);
                chk("optFlds llega como BdaSvOptFlds", n instanceof BdaSvOptFlds,
                    n == null ? "null" : n.getClass().getSimpleName());
                if (n instanceof BdaSvOptFlds) {
                    BdaSvOptFlds o = (BdaSvOptFlds) n;
                    chk("con 5 bits", o.getMaxNumBits() == 5, String.valueOf(o.getMaxNumBits()));
                    asoc.getDataValues(o);
                    chk("lectura: el valor del servidor", (o.getValue()[0] & 0xF8) == 0xA8,
                        String.format("0x%02X", o.getValue()[0] & 0xFF));
                }
                // los demás bit-strings siguen como antes
                ModelNode q = cli.findModelNode("IEDLD0/LTRK1.Beh.q", Fc.ST);
                chk("q (13 bits) sigue como BdaQuality", q instanceof BdaQuality, cls(q));
                ModelNode p = cli.findModelNode("IEDLD0/LTRK1.Pos.stVal", Fc.ST);
                chk("Dbpos (2 bits) sigue como BdaDoubleBitPos", p instanceof BdaDoubleBitPos, cls(p));
            }
        } finally {
            if (asoc != null) asoc.close();
        }

        if (args.length > 0) {
            ServerModel real = SclParser.parse(args[0]).get(0);
            int bits5 = 0;
            for (BasicDataAttribute b : real.getBasicDataAttributes()) if (b instanceof BdaSvOptFlds) bits5++;
            ServerSap sap2 = new ServerSap(puerto + 1, 0, null, real, null);
            sap2.startListening(new ServerEventListener() {
                public List<ServiceError> write(List<BasicDataAttribute> bdas) { return null; }
                public void serverStoppedListening(ServerSap s) { }
            });
            ClientAssociation a2 = new ClientSap().associate(InetAddress.getByName("127.0.0.1"), puerto + 1, null, OYENTE);
            try {
                ServerModel cli2 = null;
                String error = "";
                try { cli2 = a2.retrieveModel(); } catch (ServiceError e) { error = e.getMessage(); }
                int llegan = 0;
                if (cli2 != null) for (BasicDataAttribute b : cli2.getBasicDataAttributes()) if (b instanceof BdaSvOptFlds) llegan++;
                chk("archivo: retrieveModel()", cli2 != null, cli2 != null ? "trae el modelo" : error);
                chk("archivo: SvOptFlds en servidor y cliente", cli2 != null && llegan == bits5 && bits5 > 0,
                    bits5 + " / " + llegan);
            } finally {
                a2.close();
                sap2.stop();
            }
        }
        sap.stop();

        System.out.println(fallas == 0 ? "\nTODO BIEN" : "\n" + fallas + " FALLA(S)");
        System.exit(fallas == 0 ? 0 : 1);
    }

    // Con listener null la librería tira NullPointerException en su hilo receptor al cerrar.
    static final ClientEventListener OYENTE = new ClientEventListener() {
        public void newReport(Report r) { }
        public void associationClosed(java.io.IOException e) { }
    };

    static String cls(ModelNode n) { return n == null ? "null" : n.getClass().getSimpleName(); }

    static String scl() {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
            + "<SCL xmlns=\"http://www.iec.ch/61850/2003/SCL\" version=\"2007\" revision=\"B\"><Header id=\"t\"/>"
            + "<IED name=\"IED\"><AccessPoint name=\"AP\"><Server><Authentication/><LDevice inst=\"LD0\">"
            + "<LN0 lnClass=\"LLN0\" inst=\"\" lnType=\"LLN0_T\"/>"
            + "<LN lnClass=\"LTRK\" inst=\"1\" lnType=\"LTRK_T\"/>"
            + "</LDevice></Server></AccessPoint></IED><DataTypeTemplates>"
            + "<LNodeType id=\"LLN0_T\" lnClass=\"LLN0\"><DO name=\"Beh\" type=\"INS_T\"/></LNodeType>"
            + "<LNodeType id=\"LTRK_T\" lnClass=\"LTRK\"><DO name=\"Beh\" type=\"INS_T\"/>"
            + "<DO name=\"Pos\" type=\"DPC_T\"/><DO name=\"MsvcbTrk\" type=\"MSVTRK_T\"/></LNodeType>"
            + "<DOType id=\"INS_T\" cdc=\"INS\"><DA name=\"stVal\" fc=\"ST\" bType=\"INT32\"/>"
            + "<DA name=\"q\" fc=\"ST\" bType=\"Quality\"/></DOType>"
            + "<DOType id=\"DPC_T\" cdc=\"DPC\"><DA name=\"stVal\" fc=\"ST\" bType=\"Dbpos\"/></DOType>"
            + "<DOType id=\"MSVTRK_T\" cdc=\"MTS\"><DA name=\"svCBRef\" fc=\"SR\" bType=\"ObjRef\"/>"
            + "<DA name=\"smpRate\" fc=\"SR\" bType=\"INT16U\"/>"
            + "<DA name=\"optFlds\" fc=\"SR\" bType=\"SvOptFlds\"/></DOType>"
            + "</DataTypeTemplates></SCL>";
    }
}
