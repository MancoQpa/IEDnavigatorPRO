package com.iednavigator;

import org.pcap4j.core.*;
import org.pcap4j.packet.*;
import org.pcap4j.packet.namednumber.EtherType;
import org.pcap4j.util.MacAddress;

import java.io.ByteArrayOutputStream;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/**
 * GOOSE Publisher using pcap4j
 * Publishes IEC 61850 GOOSE messages to network
 */
public class GoosePublisher {

    // GOOSE Ethertype
    private static final EtherType GOOSE_ETHERTYPE = EtherType.getInstance((short) 0x88B8);

    // Default GOOSE multicast MAC (01-0C-CD-01-00-00 to 01-0C-CD-01-01-FF)
    private static final MacAddress DEFAULT_DST_MAC = MacAddress.getByName("01-0C-CD-01-00-01");

    private PcapHandle sendHandle;
    private PcapNetworkInterface selectedInterface;
    private MacAddress srcMac;
    private MacAddress dstMac = DEFAULT_DST_MAC;

    private volatile boolean publishing = false;
    private ScheduledExecutorService scheduler;
    private Consumer<String> logListener;
    private Consumer<PublishedMessage> publishListener;

    /**
     * Represents a published GOOSE message for GUI feedback
     */
    public static class PublishedMessage {
        public String timestamp;
        public int appId;
        public int stNum;
        public int sqNum;
        public String gocbRef;
        public String goId;
        public String datSet;
        public List<DataValue> dataValues;
    }

    // GOOSE parameters
    private String gocbRef = "simulated/LLN0$GO$gcb01";
    private String goId = "GOOSE_SIM";
    private String datSet = "simulated/LLN0$DataSet1";
    private int appId = 0x0001;
    private int confRev = 1;
    private volatile int stNum = 1;
    private volatile int sqNum = 0;
    /**
     * Campo t de la PDU: hora del ultimo cambio de estado (cuando subio stNum), no la de cada
     * trama (IEC 61850-8-1). Las retransmisiones y el latido repiten el mismo t. Null hasta la
     * primera trama, que lo fija.
     */
    private volatile byte[] tEvento;
    // Serializa las mutaciones de stNum/sqNum entre el hilo del heartbeat y el hilo que dispara
    // el cambio de estado, y unifica la convención "publicar y LUEGO incrementar" para que
    // sqNum sea estrictamente monótono dentro de un mismo stNum (IEC 61850-8-1).
    private final Object counterLock = new Object();
    // Simulado por defecto: esto corre en una PC, no en un IED. Declararlo es lo que
    // permite que un equipo suscripto ignore estas tramas mientras no este el mismo en
    // modo simulacion (LPHD.Sim), que es la proteccion que evita que una inyeccion de
    // ensayo haga actuar a la proteccion real. Se puede desmarcar desde el panel para
    // alimentar herramientas que no entiendan de simulacion.
    private boolean testMode = true;
    private boolean needsCommissioning = false;

    // VLAN 802.1Q (de Communication/GSE del SCL); -1 = sin etiqueta VLAN
    private int vlanId = -1;
    private int vlanPriority = 4; // prioridad por defecto GOOSE según IEC 61850-8-1

    // Data values to publish
    private List<DataValue> dataValues = new ArrayList<>();

    // Heartbeat interval in ms
    private int heartbeatInterval = 1000;

    public static class DataValue {
        public enum Type {
            BOOLEAN, INTEGER, UNSIGNED, FLOAT, BITSTRING, VISIBLE_STRING, DBPOS,
            /** Hora (TimeStamp, IEC 61850-8-1 utc-time): valor byte[8] o null = ahora. */
            UTC_TIME
        }

        public Type type;
        public Object value;
        public String name;

        public DataValue(String name, Type type, Object value) {
            this.name = name;
            this.type = type;
            this.value = value;
        }
    }

    public GoosePublisher() {
        scheduler = Executors.newSingleThreadScheduledExecutor();

        // Add some default values
        dataValues.add(new DataValue("Pos.stVal", DataValue.Type.DBPOS, 1)); // OFF
        dataValues.add(new DataValue("Pos.q", DataValue.Type.BITSTRING, 0));
        dataValues.add(new DataValue("Pos.t", DataValue.Type.UTC_TIME, utcAhora()));
    }

    public void setLogListener(Consumer<String> listener) {
        this.logListener = listener;
    }

    public void setPublishListener(Consumer<PublishedMessage> listener) {
        this.publishListener = listener;
    }

    private void log(String message) {
        if (logListener != null) {
            logListener.accept(message);
        }
    }

    /**
     * Initialize publisher with network interface
     */
    public boolean init(PcapNetworkInterface nif) {
        try {
            // La interfaz se relee por nombre: la que llega puede venir de una enumeracion
            // vieja, con una MAC que ya no es la del adaptador (ver releer()).
            nif = releer(nif);
            selectedInterface = nif;

            // Get source MAC address
            srcMac = macDe(nif);

            // Open handle for sending (cerrando el anterior, que antes quedaba abierto)
            closeSendHandle();
            sendHandle = abrir(nif);
            enviosFallidos = 0;

            log(I18n.t("log.pub.initialized", nif.getDescription()));
            log(I18n.t("log.pub.srcmac", srcMac));
            return true;
        } catch (Exception e) {
            log(I18n.t("log.pub.initerror", e.getMessage()));
            return false;
        }
    }

    /**
     * Start periodic GOOSE publishing (heartbeat)
     */
    public void startPublishing() {
        // Recreate scheduler if it was shut down
        if (scheduler.isShutdown()) {
            scheduler = Executors.newSingleThreadScheduledExecutor();
        }

        publishing = true;
        sqNum = 0;

        // Latido con demora fija y no con ritmo fijo. scheduleAtFixedRate recupera las
        // ejecuciones que se perdió: tras 6 días de hibernación (2026-10-12 → 10-18) el reloj
        // del planificador había avanzado ~517.000 s y salieron ~517.000 latidos seguidos, a
        // ~340 tramas/s durante 25 minutos. Un latido no es una cuota a completar: dice "sigo
        // vivo y este es mi estado". Tras un hueco sale uno y se sigue al ritmo configurado.
        ultimoLatidoNs = 0;
        scheduler.scheduleWithFixedDelay(() -> {
            if (publishing) {
                avisarSiHuboHueco();
                synchronized (counterLock) { publishAndBump(); }
            }
        }, 0, heartbeatInterval, TimeUnit.MILLISECONDS);

        // String.valueOf y no el número: MessageFormat le pondría separador de miles.
        log(I18n.t("log.pub.started", String.valueOf(heartbeatInterval)));
    }

    /**
     * Stop periodic publishing
     */
    public void stopPublishing() {
        publishing = false;
        scheduler.shutdownNow();
        log(I18n.t("log.pub.stopped"));
    }

    /**
     * Publish a single GOOSE message (for state changes)
     */
    public void publishStateChange() {
        // stNum++ + reset de sqNum + primer envío: TODO bajo el lock, para que un tick de
        // heartbeat no se intercale entre stNum++ y sqNum=0 (race), y usando la misma
        // convención "publicar y luego incrementar" que el heartbeat.
        synchronized (counterLock) {
            stNum++;
            sqNum = 0;
            tEvento = encodeUtcTime();
            // La hora (t) de un dato es la de su ultimo cambio, como en un IED
            for (DataValue dv : dataValues) if (dv.type == DataValue.Type.UTC_TIME) dv.value = utcAhora();
            publishAndBump();  // publica sqNum=0 y deja sqNum=1
        }
        log(I18n.t("log.pub.statechange", stNum));

        // Retransmisión rápida (IEC 61850-8-1): T1=2ms, T2=4ms, T3=8ms, T4=16ms, luego heartbeat.
        // Cada envío publica el sqNum actual y lo incrementa (monótono), bajo el mismo lock.
        scheduler.schedule(() -> { synchronized (counterLock) { publishAndBump(); } }, 2, TimeUnit.MILLISECONDS);
        scheduler.schedule(() -> { synchronized (counterLock) { publishAndBump(); } }, 4, TimeUnit.MILLISECONDS);
        scheduler.schedule(() -> { synchronized (counterLock) { publishAndBump(); } }, 8, TimeUnit.MILLISECONDS);
        scheduler.schedule(() -> { synchronized (counterLock) { publishAndBump(); } }, 16, TimeUnit.MILLISECONDS);
    }

    /** Tiempo de recorrido por defecto entre intermedio y posición final, en ms. */
    public static final long TRANSITO_POR_DEFECTO_MS = 100;

    /**
     * Cambia la posición (Dbpos) del dato {@code indice} como lo hace un interruptor real: si
     * va de abierto a cerrado o al revés, primero publica INTERMEDIATE (00) como un cambio de
     * estado propio —stNum nuevo, con su retransmisión rápida— y al cabo de {@code transitoMs}
     * la posición final, con otro stNum. Así lo publica el simulador de interruptor de
     * referencia (2026-11-16: st 6 OFF, st 7 INTERMEDIATE, st 8 ON); antes la app saltaba de
     * OFF a ON en un solo stNum.
     *
     * Sin recorrido (transitoMs 0, mismo estado, o un destino que no es ON/OFF: INTERMEDIATE o
     * BAD elegidos a mano) publica el valor final en un solo cambio. Un dato BOOLEAN no tiene
     * intermedio: recibe true para ON y false para el resto.
     *
     * @param dbposFinal 0 intermedio, 1 OFF, 2 ON, 3 BAD
     */
    public void publicarManiobra(int indice, int dbposFinal, long transitoMs) {
        if (indice < 0 || indice >= dataValues.size()) return;
        DataValue dv = dataValues.get(indice);
        if (dv.type == DataValue.Type.BOOLEAN) {
            setDataValue(indice, dbposFinal == 2);
            publishStateChange();
            return;
        }
        int actual = dv.value instanceof Number ? ((Number) dv.value).intValue() : -1;
        boolean recorre = transitoMs > 0 && actual != dbposFinal
                && (actual == 1 || actual == 2) && (dbposFinal == 1 || dbposFinal == 2);
        if (!recorre) {
            setDataValue(indice, dbposFinal);
            publishStateChange();
            return;
        }
        setDataValue(indice, 0);
        publishStateChange();
        scheduler.schedule(() -> {
            setDataValue(indice, dbposFinal);
            publishStateChange();
        }, transitoMs, TimeUnit.MILLISECONDS);
    }

    /** Momento del último latido (System.nanoTime), para detectar huecos. 0 = todavía ninguno. */
    private volatile long ultimoLatidoNs = 0;

    /**
     * Si entre dos latidos pasó mucho más que el período —la PC hibernó o se suspendió—, lo
     * deja en el log. Los suscriptores ya lo vieron por el timeAllowedToLive vencido; lo que
     * faltaba era el rastro de este lado: el 2026-10-18 no había nada que lo mostrara.
     */
    private void avisarSiHuboHueco() {
        long ahora = System.nanoTime();
        long previo = ultimoLatidoNs;
        ultimoLatidoNs = ahora;
        if (previo == 0) return;
        long huecoMs = (ahora - previo) / 1_000_000L;
        if (huecoMs > 3L * heartbeatInterval) {
            log(I18n.t("log.pub.resumed", String.valueOf(huecoMs / 1000)));
        }
    }

    /**
     * Publica una trama GOOSE con el sqNum actual y luego incrementa sqNum. Convención única
     * "publicar y luego incrementar" que garantiza sqNum monótono dentro de un stNum.
     * El llamador DEBE tener tomado {@code counterLock}.
     */
    private void publishAndBump() {
        try {
            publishGoose();
            if (enviosFallidos > 0) {
                log(I18n.t("log.pub.recovered", String.valueOf(enviosFallidos)));
                enviosFallidos = 0;
            }
        } catch (Exception e) {
            log(I18n.t("log.pub.error", e.getMessage()));
            enviosFallidos++;
            if (enviosFallidos == FALLOS_PARA_REABRIR || enviosFallidos % REINTENTAR_CADA == 0) {
                reabrirInterfaz();
            }
        }
        sqNum++;
        if (sqNum > 65535) sqNum = 0;
    }

    // ─── Recuperación del envío L2 ────────────────────────────────────────────────
    //
    // 2026-10-19: tras una suspensión la Wi-Fi reconectó con otra MAC (Windows usa una
    // aleatoria por red y la renovó). El publicador seguía armando las tramas con la MAC de
    // antes y el driver las rechazaba todas: "PacketSendPacket failed" una vez por segundo
    // durante una hora, sin que saliera nada. Detener y volver a publicar no lo arreglaba,
    // porque la interfaz venía de una enumeración vieja con la MAC vieja.

    /** Envíos fallidos seguidos antes de releer la interfaz y reabrir el handle. */
    private static final int FALLOS_PARA_REABRIR = 3;
    /** Si sigue fallando, se vuelve a intentar cada tantos envíos (no en cada uno). */
    private static final int REINTENTAR_CADA = 30;

    /** Envíos fallidos seguidos. Solo se toca con counterLock tomado (o desde init). */
    private int enviosFallidos = 0;

    /**
     * La misma interfaz, enumerada de nuevo. pcap4j guarda la MAC en el objeto al enumerar,
     * así que uno viejo puede tener una que el adaptador ya no usa. El nombre del dispositivo
     * (\Device\NPF_{GUID}) no cambia. Si no se puede releer, se sigue con la que había.
     */
    private static PcapNetworkInterface releer(PcapNetworkInterface nif) {
        try {
            PcapNetworkInterface actual = Pcaps.getDevByName(nif.getName());
            if (actual != null && !actual.getLinkLayerAddresses().isEmpty()) return actual;
        } catch (Exception ignore) {
            // se sigue con la que había: peor que releerla, pero no peor que antes
        }
        return nif;
    }

    private static MacAddress macDe(PcapNetworkInterface nif) {
        return MacAddress.getByAddress(nif.getLinkLayerAddresses().get(0).getAddress());
    }

    private static PcapHandle abrir(PcapNetworkInterface nif) throws PcapNativeException {
        return nif.openLive(65536, PcapNetworkInterface.PromiscuousMode.PROMISCUOUS, 10);
    }

    /**
     * Relee la interfaz y reabre el handle de envío, con la MAC que tenga ahora. Se llama
     * desde publishAndBump(), con counterLock tomado, así que ningún otro envío usa el handle
     * mientras se cambia. Solo en modo L2: en UDP o loopback no hay handle que reabrir.
     */
    private void reabrirInterfaz() {
        if (selectedInterface == null || sendHandle == null) return;
        try {
            PcapNetworkInterface actual = releer(selectedInterface);
            MacAddress nueva = macDe(actual);
            PcapHandle nuevo = abrir(actual);
            PcapHandle viejo = sendHandle;
            MacAddress anterior = srcMac;
            sendHandle = nuevo;
            selectedInterface = actual;
            srcMac = nueva;
            if (viejo.isOpen()) viejo.close();
            log(I18n.t("log.pub.reopened", String.valueOf(enviosFallidos), anterior, nueva));
        } catch (Exception e) {
            log(I18n.t("log.pub.reopenerror", e.getMessage()));
        }
    }

    /**
     * Build and send GOOSE packet
     */
    private void publishGoose() throws Exception {
        // Only send to network if handle is available AND open (en modo UDP/loopback no hay handle;
        // el && isOpen() evita usar un handle L2 cerrado que haya quedado de una sesión previa).
        if (sendHandle != null && sendHandle.isOpen()) {
            byte[] goosePdu = buildGoosePdu();
            byte[] payload = buildGoosePayload(goosePdu);

            // Build Ethernet packet with padding enabled
            EthernetPacket.Builder ethBuilder = new EthernetPacket.Builder();
            ethBuilder.dstAddr(dstMac)
                      .srcAddr(srcMac)
                      .paddingAtBuild(true);  // Enable automatic Ethernet padding

            if (vlanId >= 0) {
                // Etiqueta 802.1Q con VLAN-ID/VLAN-PRIORITY del SCL
                Dot1qVlanTagPacket.Builder vlanBuilder = new Dot1qVlanTagPacket.Builder();
                vlanBuilder.priority((byte) vlanPriority)
                           .cfi(false)
                           .vid((short) vlanId)
                           .type(GOOSE_ETHERTYPE)
                           .payloadBuilder(new UnknownPacket.Builder().rawData(payload));
                ethBuilder.type(EtherType.DOT1Q_VLAN_TAGGED_FRAMES)
                          .payloadBuilder(vlanBuilder);
            } else {
                ethBuilder.type(GOOSE_ETHERTYPE)
                          .payloadBuilder(new UnknownPacket.Builder().rawData(payload));
            }

            EthernetPacket packet = ethBuilder.build();

            // Send packet
            sendHandle.sendPacket(packet);
        }

        // Notify publish listener (for GUI table feedback)
        notifyPublishListener();
    }

    /**
     * Notify the publish listener with current message state
     */
    private void notifyPublishListener() {
        if (publishListener != null) {
            try {
                PublishedMessage msg = new PublishedMessage();
                msg.timestamp = new java.text.SimpleDateFormat("HH:mm:ss.SSS").format(new java.util.Date());
                msg.appId = appId;
                msg.stNum = stNum;
                msg.sqNum = sqNum;
                msg.gocbRef = gocbRef;
                msg.goId = goId;
                msg.datSet = datSet;
                msg.dataValues = new ArrayList<>(dataValues);
                publishListener.accept(msg);
            } catch (Exception e) {
                // Don't let listener errors break publishing
            }
        }
    }

    /**
     * Build GOOSE payload (APPID + Length + Reserved + PDU)
     */
    private byte[] buildGoosePayload(byte[] pdu) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();

        // APPID (2 bytes)
        baos.write((appId >> 8) & 0xFF);
        baos.write(appId & 0xFF);

        // Length (2 bytes) - 8 header bytes + PDU
        int length = 8 + pdu.length;
        baos.write((length >> 8) & 0xFF);
        baos.write(length & 0xFF);

        // Reserved1 (2 bytes). El bit 15 es el S-bit ("Simulated") y debe coincidir con
        // el campo simulation del PDU; Wireshark marca como trama invalida el caso de una
        // puesta y la otra no. Antes iba a cero fijo, sin campo ni setter que lo alcanzara.
        baos.write(testMode ? 0x80 : 0x00);
        baos.write(0);

        // Reserved2 (2 bytes)
        baos.write(0);
        baos.write(0);

        // GOOSE PDU
        try {
            baos.write(pdu);
        } catch (Exception e) {}

        return baos.toByteArray();
    }

    /**
     * Build GOOSE PDU (ASN.1 BER encoded)
     */
    private byte[] buildGoosePdu() {
        ByteArrayOutputStream pdu = new ByteArrayOutputStream();

        // Build inner content first
        ByteArrayOutputStream content = new ByteArrayOutputStream();

        // gocbRef [0] VISIBLE-STRING
        writeTagLengthValue(content, 0x80, gocbRef.getBytes());

        // timeAllowedToLive [1] INTEGER (ms)
        writeTagLengthValue(content, 0x81, encodeInteger(heartbeatInterval * 2));

        // datSet [2] VISIBLE-STRING
        writeTagLengthValue(content, 0x82, datSet.getBytes());

        // goID [3] VISIBLE-STRING (optional)
        if (goId != null && !goId.isEmpty()) {
            writeTagLengthValue(content, 0x83, goId.getBytes());
        }

        // t [4] UtcTime (8 bytes)
        byte[] t = tEvento;
        if (t == null) { t = encodeUtcTime(); tEvento = t; }
        writeTagLengthValue(content, 0x84, t);

        // stNum [5] INTEGER
        writeTagLengthValue(content, 0x85, encodeInteger(stNum));

        // sqNum [6] INTEGER
        writeTagLengthValue(content, 0x86, encodeInteger(sqNum));

        // test [7] BOOLEAN
        writeTagLengthValue(content, 0x87, new byte[]{(byte) (testMode ? 0xFF : 0x00)});

        // confRev [8] INTEGER
        writeTagLengthValue(content, 0x88, encodeInteger(confRev));

        // ndsCom [9] BOOLEAN
        writeTagLengthValue(content, 0x89, new byte[]{(byte) (needsCommissioning ? 0xFF : 0x00)});

        // numDatSetEntries [10] INTEGER
        writeTagLengthValue(content, 0x8A, encodeInteger(dataValues.size()));

        // allData [11] SEQUENCE
        byte[] allData = encodeAllData();
        writeTagLengthValue(content, 0xAB, allData);

        // Wrap in goosePdu [APPLICATION 1]
        byte[] contentBytes = content.toByteArray();
        pdu.write(0x61);  // Tag for goosePdu
        writeLength(pdu, contentBytes.length);
        try {
            pdu.write(contentBytes);
        } catch (Exception e) {}

        return pdu.toByteArray();
    }

    /**
     * Encode all data values
     */
    private byte[] encodeAllData() {
        ByteArrayOutputStream data = new ByteArrayOutputStream();

        for (DataValue dv : dataValues) {
            switch (dv.type) {
                case BOOLEAN:
                    writeTagLengthValue(data, 0x83, new byte[]{(byte) ((Boolean) dv.value ? 0xFF : 0x00)});
                    break;
                case INTEGER:
                    writeTagLengthValue(data, 0x85, encodeInteger((Integer) dv.value));
                    break;
                case UNSIGNED:
                    writeTagLengthValue(data, 0x86, encodeInteger(((Number) dv.value).intValue()));
                    break;
                case FLOAT:
                    writeTagLengthValue(data, 0x87, encodeFloat((Float) dv.value));
                    break;
                case BITSTRING:
                    // Calidad (q): bit-string de 13 bits (IEC 61850-8-1). Antes salia en un byte,
                    // con 8 bits, y lo que pasaba del octavo bit se perdia (test, operatorBlocked).
                    writeTagLengthValue(data, 0x84, codificarCalidad(((Number) dv.value).intValue()));
                    break;
                case DBPOS:
                    // DoubleBitPos as bitstring (2 bits): 00=intermediate, 01=off, 10=on, 11=bad
                    int dbpos = ((Number) dv.value).intValue();
                    writeTagLengthValue(data, 0x84, new byte[]{0x06, (byte) (dbpos << 6)});
                    break;
                case VISIBLE_STRING:
                    writeTagLengthValue(data, 0x8A, ((String) dv.value).getBytes());
                    break;
                case UTC_TIME:
                    // utc-time [17]: 4 bytes de segundos, 3 de fraccion y 1 de calidad de hora
                    byte[] t = dv.value instanceof byte[] && ((byte[]) dv.value).length == 8
                            ? (byte[]) dv.value : utcAhora();
                    writeTagLengthValue(data, 0x91, t);
                    break;
            }
        }

        return data.toByteArray();
    }

    /**
     * Calidad como bit-string de 13 bits: un byte de relleno (3) y dos de datos. El entero usa la
     * numeracion de bits de IEC 61850-7-3 (la de libiec61850): el bit n de la norma es 1 << n.
     * Asi 0x0002 = invalid, 0x0003 = questionable, 0x0400 = substituted, 0x0800 = test,
     * 0x1000 = operatorBlocked. En la trama el bit 0 de la norma es el mas alto del primer byte.
     */
    static byte[] utcAhora() {
        return utc(System.currentTimeMillis());
    }

    /**
     * Hora UTC de IEC 61850-8-1 (8 bytes): segundos desde 1970 (4), fraccion de segundo en 24 bits
     * (3) y calidad de la hora (1): 0x0A = exactitud de 10 bits, reloj no sincronizado afuera.
     */
    static byte[] utc(long ms) {
        long seg = ms / 1000;
        long frac = ((ms % 1000) << 24) / 1000;
        return new byte[]{(byte) (seg >> 24), (byte) (seg >> 16), (byte) (seg >> 8), (byte) seg,
                (byte) (frac >> 16), (byte) (frac >> 8), (byte) frac, 0x0A};
    }

    static byte[] codificarCalidad(int q) {
        byte[] b = new byte[]{0x03, 0, 0};
        for (int i = 0; i < 13; i++) {
            if (((q >> i) & 1) != 0) b[1 + i / 8] |= (byte) (0x80 >> (i % 8));
        }
        return b;
    }

    private void writeTagLengthValue(ByteArrayOutputStream baos, int tag, byte[] value) {
        baos.write(tag);
        writeLength(baos, value.length);
        try {
            baos.write(value);
        } catch (Exception e) {}
    }

    private void writeLength(ByteArrayOutputStream baos, int length) {
        if (length < 128) {
            baos.write(length);
        } else if (length < 256) {
            baos.write(0x81);
            baos.write(length);
        } else {
            baos.write(0x82);
            baos.write((length >> 8) & 0xFF);
            baos.write(length & 0xFF);
        }
    }

    private byte[] encodeInteger(int value) {
        if (value == 0) {
            return new byte[]{0};
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        boolean started = false;
        for (int i = 3; i >= 0; i--) {
            int b = (value >> (i * 8)) & 0xFF;
            if (b != 0 || started || i == 0) {
                // Handle sign extension
                if (!started && (b & 0x80) != 0 && value > 0) {
                    baos.write(0);
                }
                baos.write(b);
                started = true;
            }
        }
        return baos.toByteArray();
    }

    private byte[] encodeFloat(float value) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        baos.write(0x08);  // Single precision indicator
        int bits = Float.floatToIntBits(value);
        baos.write((bits >> 24) & 0xFF);
        baos.write((bits >> 16) & 0xFF);
        baos.write((bits >> 8) & 0xFF);
        baos.write(bits & 0xFF);
        return baos.toByteArray();
    }

    private byte[] encodeUtcTime() {
        // UTC Time: 4 bytes seconds since 1970, 3 bytes fraction, 1 byte quality
        long now = System.currentTimeMillis();
        int seconds = (int) (now / 1000);
        int fraction = (int) ((now % 1000) * 16777); // Scale to 24-bit fraction

        return new byte[]{
            (byte) ((seconds >> 24) & 0xFF),
            (byte) ((seconds >> 16) & 0xFF),
            (byte) ((seconds >> 8) & 0xFF),
            (byte) (seconds & 0xFF),
            (byte) ((fraction >> 16) & 0xFF),
            (byte) ((fraction >> 8) & 0xFF),
            (byte) (fraction & 0xFF),
            0x18  // Quality: clockNotSynchronized=false, leapSecondsKnown=true
        };
    }

    /**
     * Close and cleanup
     */
    public void close() {
        stopPublishing();
        scheduler.shutdown();
        closeSendHandle();
    }

    /**
     * Cierra y LIBERA (pone en null) el handle pcap de envío L2. Antes close() lo cerraba pero
     * no lo anulaba, por lo que al cambiar a modo UDP/loopback el heartbeat seguía intentando
     * enviar por pcap sobre un handle cerrado (pcap_sendpacket: PacketSendPacket failed).
     */
    public void closeSendHandle() {
        if (sendHandle != null) {
            if (sendHandle.isOpen()) sendHandle.close();
            sendHandle = null;
        }
    }

    // Getters and setters
    public void setGocbRef(String gocbRef) { this.gocbRef = gocbRef; }
    public void setGoId(String goId) { this.goId = goId; }
    public void setDatSet(String datSet) { this.datSet = datSet; }
    public void setAppId(int appId) { this.appId = appId; }
    public void setConfRev(int confRev) { this.confRev = confRev; }
    public void setTestMode(boolean testMode) { this.testMode = testMode; }
    public boolean isTestMode() { return testMode; }
    public int getHeartbeatInterval() { return this.heartbeatInterval; }
    public void setHeartbeatInterval(int ms) { this.heartbeatInterval = ms; }
    public void setDstMac(String mac) { this.dstMac = MacAddress.getByName(mac); }
    public void setVlan(int vlanId, int vlanPriority) {
        this.vlanId = vlanId;
        if (vlanPriority >= 0 && vlanPriority <= 7) this.vlanPriority = vlanPriority;
    }

    public List<DataValue> getDataValues() { return dataValues; }
    public void setDataValues(List<DataValue> values) { this.dataValues = values; }

    public void setDataValue(int index, Object value) {
        if (index >= 0 && index < dataValues.size()) {
            dataValues.get(index).value = value;
        }
    }

    public int getStNum() { return stNum; }
    public int getSqNum() { return sqNum; }
    public boolean isPublishing() { return publishing; }
    public String getGocbRef() { return gocbRef; }
    public String getGoId() { return goId; }
    public int getAppId() { return appId; }
    public String getDatSet() { return datSet; }

    /**
     * Reset counters (stNum and sqNum) to initial values
     */
    public void resetCounters() {
        stNum = 1;
        sqNum = 0;
        log(I18n.t("log.pub.countersreset"));
    }

    /**
     * Set stNum directly (for synchronization)
     */
    public void setStNum(int value) {
        this.stNum = value;
    }
}
