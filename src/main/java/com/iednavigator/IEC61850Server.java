package com.iednavigator;

import com.beanit.iec61850bean.*;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.*;
import java.util.Collection;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.*;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * Servidor IEC 61850 usando iec61850bean
 * Basado en el codigo de la APK Android que funciona correctamente
 */
public class IEC61850Server implements ServerEventListener {

    private ServerSap serverSap;
    private ServerModel serverModel;
    private int port = 102;
    private boolean running = false;

    // Referencias a nodos para actualizacion
    private final Map<String, BasicDataAttribute> attributeRefs = new HashMap<>();

    // Listener para eventos
    private ServerListener listener;

    public interface ServerListener {
        void onServerStarted(int port);
        void onServerStopped();
        void onClientWrite(String nodeRef, String value);
        void onError(String message);
        default void onLog(String message) {}  // opcional: log informativo a la GUI
    }

    public void setServerListener(ServerListener listener) {
        this.listener = listener;
    }

    // Cache de modelos parseados para selección de IED
    // parsedModels: un ServerModel por AccessPoint (resultado directo de SclParser)
    // mergedModels: un ServerModel por IED (todos los AccessPoints fusionados)
    private List<ServerModel> parsedModels = null;
    private List<ServerModel> mergedModels = null;
    private String currentSclPath = null;
    private int loadedIedIndex = 0;

    /**
     * Obtiene la lista de IEDs disponibles en un archivo SCL: los nombres de sus {@code <IED>},
     * en orden. No construye ningún modelo.
     *
     * Hasta 2026-10-21 parseaba aquí el archivo entero con SclParser y fusionaba los modelos de
     * todos los IED, para después usar uno: con un SCD de subestación (24 MB, 52 IEDs) eran
     * 5 min 26 s antes de que apareciera la lista, y luego 3 s para el elegido. Ahora se leen
     * los nombres del XML y el modelo de cada IED se arma recién cuando se lo pide
     * (modeloDelIed), recortando el archivo a ese IED. Es lo que ya hacía el simulador Android.
     *
     * El índice que devuelve es la posición del {@code <IED>} en el archivo: es el que reciben
     * loadSclFileWithIED() y getMergedModel().
     */
    public List<String> getAvailableIEDs(String sclPath) {
        List<String> iedNames = new ArrayList<>();
        try {
            File sclFile = new File(sclPath);
            if (!sclFile.exists()) return iedNames;

            long t0 = System.currentTimeMillis();
            NodeList ieds = parsearDom(sclFile).getElementsByTagNameNS("*", "IED");
            for (int i = 0; i < ieds.getLength(); i++) {
                String name = ((Element) ieds.item(i)).getAttribute("name");
                iedNames.add((name == null || name.isEmpty()) ? "IED_" + i : name);
            }
            currentSclPath = sclPath;
            parsedModels = null;
            mergedModels = new ArrayList<>(Collections.nCopies(iedNames.size(), (ServerModel) null));
            System.out.println("[SERVER] " + iedNames.size() + " IED(s) listados en "
                    + (System.currentTimeMillis() - t0) + " ms");
        } catch (Exception e) {
            System.err.println("[SERVER] Error getting IED list: " + e.getMessage());
        }
        return iedNames;
    }

    /** DOM del archivo, con espacios de nombres: listar y recortar tienen que ver lo mismo. */
    private static Document parsearDom(File scl) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        return factory.newDocumentBuilder().parse(scl);
    }

    /**
     * Modelo del IED iedIndex (posición en getAvailableIEDs), con todos sus AccessPoints
     * fusionados. Se arma la primera vez que se pide y queda en caché.
     *
     * Si el archivo tiene más de un IED, se recorta a ese IED antes de parsear: SclParser no
     * sabe parsear un IED puntual, siempre parsea el archivo entero. Así todos los modelos que
     * devuelve son de ese IED y se fusionan todos. Un IED sin AccessPoint con servidor no da
     * modelo: devuelve null.
     */
    private ServerModel modeloDelIed(String sclPath, int iedIndex) throws Exception {
        if (mergedModels == null || !sclPath.equals(currentSclPath)) getAvailableIEDs(sclPath);
        if (mergedModels == null || iedIndex < 0 || iedIndex >= mergedModels.size()) return null;
        ServerModel enCache = mergedModels.get(iedIndex);
        if (enCache != null) return enCache;

        long t0 = System.currentTimeMillis();
        File recortado = recortarAlIed(new File(sclPath), iedIndex);
        String base = (recortado != null) ? recortado.getAbsolutePath() : sclPath;
        String expandido = null;
        try {
            expandido = expandSclArrays(base);
            List<ServerModel> modelos = parseSclTolerante(new File(expandido));
            if (modelos == null || modelos.isEmpty()) return null;
            ServerModel m = mergeModels(modelos, 0, modelos.size());
            mergedModels.set(iedIndex, m);
            System.out.println("[SERVER] IED " + iedIndex + ": " + modelos.size() + " AccessPoint(s), "
                    + m.getChildren().size() + " LDs, en " + (System.currentTimeMillis() - t0) + " ms");
            return m;
        } finally {
            if (recortado != null) recortado.delete();
            if (expandido != null && !expandido.equals(base) && !expandido.equals(sclPath)) {
                new File(expandido).delete();
            }
        }
    }

    /**
     * Copia del archivo con un solo {@code <IED>}, el de la posición iedIndex. También saca los
     * {@code <ConnectedAP>} de los IED quitados. NO toca DataTypeTemplates: los tipos son
     * compartidos. Devuelve null si el archivo tiene un solo IED (no hay nada que recortar).
     * Portado del simulador Android (SclFileParser.recortarAlIed).
     */
    private File recortarAlIed(File scl, int iedIndex) throws Exception {
        Document doc = parsearDom(scl);
        NodeList ieds = doc.getElementsByTagNameNS("*", "IED");
        if (ieds.getLength() <= 1) return null;
        if (iedIndex < 0 || iedIndex >= ieds.getLength()) {
            throw new IllegalArgumentException("IED " + iedIndex + " fuera de rango (" + ieds.getLength() + ")");
        }
        Element elegido = (Element) ieds.item(iedIndex);
        String nombre = elegido.getAttribute("name");

        List<Element> aBorrar = new ArrayList<>();
        for (int i = 0; i < ieds.getLength(); i++) {
            if (ieds.item(i) != elegido) aBorrar.add((Element) ieds.item(i));
        }
        NodeList caps = doc.getElementsByTagNameNS("*", "ConnectedAP");
        for (int i = 0; i < caps.getLength(); i++) {
            Element cap = (Element) caps.item(i);
            if (!nombre.equals(cap.getAttribute("iedName"))) aBorrar.add(cap);
        }
        for (Element e : aBorrar) {
            if (e.getParentNode() != null) e.getParentNode().removeChild(e);
        }

        File salida = File.createTempFile("ied_recortado_", ".scd");
        salida.deleteOnExit();
        Transformer t = TransformerFactory.newInstance().newTransformer();
        t.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
        t.setOutputProperty(OutputKeys.INDENT, "no");
        t.transform(new DOMSource(doc), new StreamResult(salida));
        if (listener != null) listener.onLog("[SCL] Recortado al IED " + nombre + ": "
                + (scl.length() / 1024) + " KB -> " + (salida.length() / 1024) + " KB");
        return salida;
    }

    /**
     * Fusiona los LDs y DataSets de varios AccessPoints consecutivos en un único ServerModel.
     * fromIdx es inclusivo, toIdx es exclusivo.
     *
     * Después de fusionar, re-resuelve el campo package-private Rcb.dataSet para todos los RCBs
     * del modelo fusionado. SclParser solo resuelve referencias dentro del mismo AccessPoint;
     * referencias cruzadas entre APs quedan en null, lo que causa que iec61850bean responda
     * PARAMETER_VALUE_INAPPROPRIATE cuando un cliente llama retrieveModel().
     */
    private ServerModel mergeModels(List<ServerModel> models, int fromIdx, int toIdx) {
        List<LogicalDevice> allLDs = new ArrayList<>();
        List<DataSet> allDataSets = new ArrayList<>();

        for (int i = fromIdx; i < toIdx && i < models.size(); i++) {
            ServerModel m = models.get(i);
            for (ModelNode child : m.getChildren()) {
                if (child instanceof LogicalDevice) {
                    allLDs.add((LogicalDevice) child);
                }
            }
            Collection<DataSet> ds = m.getDataSets();
            if (ds != null) allDataSets.addAll(ds);
        }

        ServerModel merged = new ServerModel(allLDs, allDataSets);
        relinkRcbDataSets(merged);
        return merged;
    }

    /**
     * Re-resuelve el campo Rcb.dataSet (package-private en iec61850bean) para todos los RCBs
     * del modelo fusionado, usando reflexión.
     *
     * Cuando SclParser construye modelos por AccessPoint separados, los RCBs que referencian
     * DataSets de otro AccessPoint quedan con dataSet=null. Tras fusionar, el DataSet existe
     * en el modelo pero el campo no fue actualizado. Este método lo corrige.
     *
     * Para cualquier RCB cuyo datSet no pueda resolverse (ni por referencia exacta ni por
     * coincidencia de sufijo), limpia el valor del atributo para que el cliente no solicite
     * un DataSet inexistente.
     */
    /** Busca el campo de tipo DataSet en la jerarquía de clases (recorre superclases). */
    private static java.lang.reflect.Field findDataSetField(Class<?> cls) {
        Class<?> c = cls;
        while (c != null && c != Object.class) {
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                if (DataSet.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    return f;
                }
            }
            c = c.getSuperclass();
        }
        return null;
    }

    private void relinkRcbDataSets(ServerModel model) {
        // Índice de DataSets: referencia completa → objeto
        Map<String, DataSet> dsIndex = new HashMap<>();
        Collection<DataSet> allDs = model.getDataSets();
        if (allDs != null) {
            for (DataSet ds : allDs) {
                dsIndex.put(ds.getReferenceStr(), ds);
                // También indexar con '$' en lugar de '.' (formato alternativo que usa iec61850bean)
                String altRef = ds.getReferenceStr().replaceAll("\\.(?=[^./]+$)", "\\$");
                dsIndex.put(altRef, ds);
            }
        }

        // Obtener el campo DataSet por reflexión buscando por tipo en la jerarquía
        java.lang.reflect.Field urcbDataSetField = findDataSetField(Urcb.class);
        java.lang.reflect.Field brcbDataSetField = findDataSetField(Brcb.class);
        int linked = 0, cleared = 0;

        for (ModelNode ldNode : model.getChildren()) {
            if (!(ldNode instanceof LogicalDevice)) continue;
            for (ModelNode lnNode : ldNode.getChildren()) {
                if (!(lnNode instanceof LogicalNode)) continue;
                LogicalNode ln = (LogicalNode) lnNode;

                Collection<Urcb> urcbs = ln.getUrcbs();
                if (urcbs != null) {
                    for (Urcb urcb : urcbs) {
                        if (processRcbDataSet(urcb, dsIndex, urcbDataSetField, model)) linked++;
                        else cleared++;
                    }
                }
                Collection<Brcb> brcbs = ln.getBrcbs();
                if (brcbs != null) {
                    for (Brcb brcb : brcbs) {
                        if (processRcbDataSet(brcb, dsIndex, brcbDataSetField, model)) linked++;
                        else cleared++;
                    }
                }
            }
        }

        if (linked > 0 || cleared > 0) {
            System.out.println("[SERVER] RCB re-link: " + linked + " enlazados, " + cleared + " sin DataSet válido (limpiados)");
        }
    }

    /**
     * Intenta resolver el DataSet de un RCB en el modelo fusionado.
     * Si lo encuentra, actualiza Rcb.dataSet via reflexión.
     * Si no, limpia el atributo datSet para que el cliente no lo solicite.
     * @return true si se resolvió correctamente, false si se limpió
     */
    private boolean processRcbDataSet(Rcb rcb, Map<String, DataSet> dsIndex,
                                       java.lang.reflect.Field dataSetField, ServerModel model) {
        BdaVisibleString datSetAttr = rcb.getDatSet();
        if (datSetAttr == null) return true;

        String datSetVal = datSetAttr.getStringValue();
        if (datSetVal == null || datSetVal.isEmpty()) return true;

        // Buscar por referencia exacta y variantes
        DataSet found = dsIndex.get(datSetVal);
        if (found == null) {
            // Intentar reemplazando '$' por '.' (o viceversa) en el último separador
            String alt = datSetVal.contains("$")
                ? datSetVal.replaceAll("\\$(?=[^$]+$)", ".")
                : datSetVal.replaceAll("\\.(?=[^./]+$)", "\\$");
            found = dsIndex.get(alt);
        }
        if (found == null) {
            // Búsqueda por sufijo (el datSet puede ser relativo sin prefijo IED)
            String normalized = datSetVal.replace('$', '.');
            for (Map.Entry<String, DataSet> entry : dsIndex.entrySet()) {
                if (entry.getKey().endsWith("/" + normalized) || entry.getKey().endsWith("." + normalized)) {
                    found = entry.getValue();
                    break;
                }
            }
        }

        if (found != null) {
            // Actualizar el campo Rcb.dataSet via reflexión si es que era null
            if (dataSetField != null) {
                try {
                    Object current = dataSetField.get(rcb);
                    if (current == null) {
                        dataSetField.set(rcb, found);
                    }
                } catch (Exception e) {
                    // ignored — datSet string value is still correct
                }
            }
            return true;
        }

        // No se encontró el DataSet — limpiar para evitar error en retrieveModel()
        System.out.println("[SERVER] datSet '" + datSetVal + "' no encontrado en modelo — limpiando RCB " + rcb.getName());
        datSetAttr.setValue("");
        if (dataSetField != null) {
            try { dataSetField.set(rcb, null); } catch (Exception ignored) {}
        }
        return false;
    }

    /**
     * Carga un IED específico por índice (sobre la lista de IEDs únicos).
     * Usa el ServerModel ya fusionado que incluye todos los AccessPoints del IED.
     */
    public boolean loadSclFileWithIED(String sclPath, int iedIndex) {
        try {
            // Tras getAvailableIEDs(): se arma (o se toma de la caché) solo el IED elegido
            if (mergedModels != null && sclPath.equals(currentSclPath)) {
                ServerModel m = modeloDelIed(sclPath, iedIndex);
                if (m == null) {
                    System.err.println("[ERROR] El IED " + iedIndex + " no tiene servidor MMS o no se pudo cargar");
                    if (listener != null) listener.onError("El IED elegido no tiene servidor MMS (AccessPoint con <Server>)");
                    return false;
                }
                serverModel = m;
                loadedIedIndex = iedIndex;
                indexAttributes(serverModel);
                System.out.println("[SERVER] Loaded IED index " + iedIndex);
                System.out.println("[SERVER] LDs found: " + serverModel.getChildren().size());
                debugPrintModelInfo(serverModel);
                return true;
            }

            // Si no hay cache, parsear de nuevo (llamada directa sin selección previa)
            return loadSclFile(sclPath, iedIndex);
        } catch (Exception e) {
            // Como en loadSclFile(): la librería lanza también excepciones no declaradas
            // (NumberFormatException con un count no numérico), y el usuario tiene que verlas.
            System.err.println("[ERROR] SCL processing error: " + e);
            if (listener != null) {
                listener.onError("SCL processing error: " + e.getClass().getSimpleName()
                        + (e.getMessage() != null ? ": " + e.getMessage() : ""));
            }
            return false;
        }
    }

    /**
     * Pre-procesa el SCL expandiendo elementos con atributo count > 1.
     * Elementos SDO/BDA con count="N" se reemplazan por N elementos individuales
     * con nombres indexados (p.ej. phsAHar01..phsAHar50 para count=50). Los DA no: quedan
     * como arreglo (ver el comentario en el bucle). A los count no numéricos se les deduce
     * el tamaño en los tres.
     * Retorna la ruta del archivo expandido (temp) o la original si no hay arrays.
     */
    private String expandSclArrays(String sclPath) {
        if (listener != null) listener.onLog("[SCL] Iniciando expansión de arrays en: " + new File(sclPath).getName());
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);  // preservar namespace xmlns="http://www.iec.ch/61850/2003/SCL"
            DocumentBuilder builder = factory.newDocumentBuilder();
            Document doc = builder.parse(new File(sclPath));

            int totalExpanded = 0;

            int countsDeducidos = 0, countsQuitados = 0;

            // Expandir SDO, DA y BDA con atributo count
            for (String tag : new String[]{"SDO", "DA", "BDA"}) {
                // getElementsByTagNameNS("*", tag) encuentra elementos con cualquier namespace
                NodeList nodes = doc.getElementsByTagNameNS("*", tag);
                List<Element> toExpand = new ArrayList<>();
                for (int i = 0; i < nodes.getLength(); i++) {
                    Element el = (Element) nodes.item(i);
                    String countStr = el.getAttribute("count").trim();
                    if (!countStr.isEmpty()) {
                        try {
                            int count = Integer.parseInt(countStr);
                            if (count > 1) toExpand.add(el);
                        } catch (NumberFormatException e) {
                            // El count NO es un número. Por IEC 61850-6 puede ser el nombre de
                            // otro atributo, que lleva el tamaño en tiempo de ejecución. Este
                            // catch lo ignoraba en silencio y el count sobrevivía intacto hasta
                            // SclParser, que le hace Integer.parseInt y lanza una
                            // NumberFormatException — no una SclParseException—, tirando abajo
                            // el archivo entero. Medido: una sola ocurrencia en un archivo de
                            // 23 MB costaba sus 52 IEDs, después de cinco minutos de parseo.
                            //
                            // Se deduce del nombre del tipo, que suele traer el tamaño; y si no
                            // se puede, se quita el count y el elemento queda como uno solo.
                            // Degradación aceptable frente a perder el archivo.
                            int deducido = deducirCountDelTipo(el.getAttribute("type"));
                            if (deducido > 1) {
                                el.setAttribute("count", String.valueOf(deducido));
                                toExpand.add(el);
                                countsDeducidos++;
                            } else {
                                el.removeAttribute("count");
                                countsQuitados++;
                            }
                        }
                    }
                }

                for (Element el : toExpand) {
                    // Los DA se dejan como arreglo: iec61850bean los arma como Array, que es lo
                    // que expone un IED real por MMS (crvPts(0), crvPts(1)...). Expandirlos los
                    // convertía en atributos sueltos con otros nombres (crvPts00, crvPts01...) y
                    // sus valores se perdían, porque los DAI/SDI del archivo los nombran
                    // "crvPts" con ix. Desde 2026-10-21 el SclParser sombreado lee ix. SDO y
                    // BDA sí se expanden: la librería no arma arreglos de ninguno de los dos.
                    if (tag.equals("DA")) continue;
                    int count = Integer.parseInt(el.getAttribute("count").trim());
                    String name = el.getAttribute("name");
                    org.w3c.dom.Node parent = el.getParentNode();
                    String nsUri = el.getNamespaceURI();  // preservar namespace del elemento

                    // Determinar padding: mínimo 2 dígitos
                    int digits = Math.max(2, String.valueOf(count).length());

                    org.w3c.dom.NamedNodeMap attrs = el.getAttributes();

                    for (int i = 0; i < count; i++) {
                        String indexedName = name + String.format("%0" + digits + "d", i);
                        // Crear elemento con mismo namespace que el original
                        Element newEl = (nsUri != null)
                            ? doc.createElementNS(nsUri, tag)
                            : doc.createElement(tag);
                        // Copiar todos los atributos excepto count
                        for (int a = 0; a < attrs.getLength(); a++) {
                            org.w3c.dom.Attr attr = (org.w3c.dom.Attr) attrs.item(a);
                            String attrName = attr.getName();
                            if (!attrName.equals("count") && !attrName.startsWith("xmlns")) {
                                newEl.setAttribute(attrName, attr.getValue());
                            }
                        }
                        newEl.setAttribute("name", indexedName);
                        parent.insertBefore(newEl, el);
                    }
                    parent.removeChild(el);
                    totalExpanded++;
                }
            }

            if (listener != null) listener.onLog("[SCL] Arrays con count encontrados: " + totalExpanded);
            if (countsDeducidos > 0 || countsQuitados > 0) {
                String aviso = "[SCL] count no numerico: " + countsDeducidos
                        + " deducido(s) del nombre del tipo, " + countsQuitados + " quitado(s)";
                if (listener != null) listener.onLog(aviso);
                System.out.println("[SERVER] " + aviso);
            }

            // Parche de EnumTypes incompletos (hay familias que omiten ordinales estándar)
            int patchedEnums = patchMissingEnumOrdinals(doc);
            if (patchedEnums > 0) {
                if (listener != null)
                    listener.onLog("[SCL] " + patchedEnums
                        + " EnumVal sintéticos agregados (el archivo trae EnumTypes incompletos)");
                System.out.println("[SERVER] Enum patch: " + patchedEnums + " EnumVal entries added");
            }

            // <Val/> sin contenido: la librería intenta convertir "" al tipo del atributo y
            // aborta la carga entera ("invalid INT32U configured value: "). Hay archivos que
            // traen cientos. Quitarlos equivale a que el DAI no declare valor inicial, que es
            // justamente lo que el archivo quiere decir.
            int emptyVals = dropEmptyVals(doc);
            if (emptyVals > 0) {
                if (listener != null)
                    listener.onLog("[SCL] " + emptyVals + " <Val> vacíos descartados");
                System.out.println("[SERVER] Empty <Val> dropped: " + emptyVals);
            }

            // RptEnabled max fuera de 1..99: la librería aborta. Hay archivos que declaran
            // max="0", que además es inútil: ningún cliente podría habilitar ese RCB.
            int rptFixed = patchReportControlMax(doc);
            if (rptFixed > 0) {
                if (listener != null)
                    listener.onLog("[SCL] " + rptFixed + " RptEnabled con max fuera de rango corregidos");
                System.out.println("[SERVER] RptEnabled max fixed: " + rptFixed);
            }

            // Un count no numérico que se dedujo o se quitó también cambia el documento: si no
            // se escribe, a SclParser le llega el count="maxPts" original y el archivo entero
            // falla. Antes lo tapaba la expansión (un DA deducido se expandía); desde que los DA
            // quedan como arreglo (2026-10-21) hace falta contarlo aparte.
            if (totalExpanded == 0 && countsDeducidos == 0 && countsQuitados == 0
                    && patchedEnums == 0 && emptyVals == 0 && rptFixed == 0) return sclPath;

            // Escribir a archivo temporal preservando namespace
            File tempFile = File.createTempFile("ied_expanded_", ".cid");
            tempFile.deleteOnExit();
            TransformerFactory tf = TransformerFactory.newInstance();
            Transformer transformer = tf.newTransformer();
            transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
            transformer.setOutputProperty(OutputKeys.INDENT, "yes");
            transformer.setOutputProperty("{http://xml.apache.org/xslt}indent-amount", "2");
            transformer.transform(new DOMSource(doc), new StreamResult(tempFile));

            if (listener != null) listener.onLog("[SCL] " + totalExpanded + " arrays expandidos → " + tempFile.getName());
            System.out.println("[SERVER] SCL array expansion: " + totalExpanded + " arrays → " + tempFile.getAbsolutePath());
            return tempFile.getAbsolutePath();

        } catch (Exception e) {
            if (listener != null) listener.onLog("[SCL] ERROR en expansión: " + e.getMessage());
            System.err.println("[SERVER] SCL array expansion failed: " + e.getMessage());
            return sclPath;
        }
    }

    /** Tope de valores iniciales inválidos que se descartan antes de darse por vencido. */
    private static final int MAX_VALORES_DESCARTADOS = 200;

    /** ¿Entra el ordinal en un byte con signo? Decide si sintetizarlo ensancharía el EnumType. */
    private static boolean cabeEnByte(String ord) {
        try { return cabeEnByte(Integer.parseInt(ord.trim())); }
        catch (NumberFormatException e) { return false; }
    }

    private static boolean cabeEnByte(int n) {
        return n >= Byte.MIN_VALUE && n <= Byte.MAX_VALUE;
    }

    /**
     * Parsea un SCL descartando, uno por uno, los valores iniciales que la librería no sabe
     * convertir, en vez de perder el archivo entero por uno solo.
     *
     * El caso que lo motivó: un atributo booleano cuyo &lt;Val&gt; es una referencia a otro objeto
     * —convención interna de algún fabricante, no válida en SCL—. La librería aborta la carga
     * completa con "invalid boolean configured value: ...", y con eso se pierden todos los IEDs
     * del archivo por un valor inicial. La herramienta de referencia del mercado abre esos
     * mismos archivos mostrando un indicador de errores: degrada en vez de abortar, que es el
     * comportamiento a copiar.
     *
     * Perder el archivo por esto no tiene sentido: es un VALOR INICIAL, no la estructura del
     * modelo. El atributo queda con el valor por defecto de su tipo, que es la degradación
     * correcta.
     *
     * No es específico de ningún fabricante: el valor culpable viene en el mensaje de la propia
     * excepción, así que el mecanismo sirve para cualquier archivo con el mismo defecto.
     *
     * Portado del simulador; ver HALLAZGOS_DESDE_EL_SIMULADOR.md, hallazgo 2.
     */
    private List<ServerModel> parseSclTolerante(File archivo) throws SclParseException, IOException {
        byte[] actual = java.nio.file.Files.readAllBytes(archivo.toPath());
        int descartados = 0;

        while (true) {
            try {
                return SclParser.parse(new java.io.ByteArrayInputStream(actual));
            } catch (SclParseException e) {
                String malo = extraerValorInvalido(e.getMessage());
                if (malo == null || descartados >= MAX_VALORES_DESCARTADOS) throw e;

                byte[] siguiente = dropValsConTexto(actual, malo);
                if (siguiente == null) throw e;   // no había ninguno: no insistir

                descartados++;
                actual = siguiente;
                String aviso = "[SCL] valor inicial inválido descartado: \"" + malo
                        + "\" (" + descartados + ")";
                if (listener != null) listener.onLog(aviso);
                System.out.println("[SERVER] " + aviso);
            }
        }
    }

    /**
     * Saca del mensaje de la excepción el valor que no se pudo convertir.
     * Formato de la librería: "invalid &lt;tipo&gt; configured value: &lt;valor&gt;".
     */
    private String extraerValorInvalido(String mensaje) {
        if (mensaje == null) return null;
        String marca = "configured value: ";
        int i = mensaje.indexOf(marca);
        if (i < 0) {
            // Enumerado con un valor que no está en su EnumType ("-" como "sin valor", visto en
            // pulseConfig.cmdQual de una unidad de control): la librería dice "unknown enum
            // value: -" y abortaba el archivo entero. Los ordinales numéricos ("004") ya los
            // resuelve patchMissingEnumOrdinals antes de llegar acá.
            marca = "unknown enum value: ";
            i = mensaje.indexOf(marca);
        }
        if (i < 0) return null;
        String valor = mensaje.substring(i + marca.length()).trim();
        return valor.isEmpty() ? null : valor;
    }

    /**
     * Devuelve el XML sin los &lt;Val&gt; cuyo texto sea exactamente el dado, o null si no había
     * ninguno — para no reintentar en vano y quedarse en el lazo.
     */
    private byte[] dropValsConTexto(byte[] xml, String texto) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            Document doc = factory.newDocumentBuilder()
                    .parse(new java.io.ByteArrayInputStream(xml));

            NodeList vals = doc.getElementsByTagNameNS("*", "Val");
            if (vals.getLength() == 0) vals = doc.getElementsByTagName("Val");

            List<Element> aBorrar = new ArrayList<>();
            for (int i = 0; i < vals.getLength(); i++) {
                Element val = (Element) vals.item(i);
                if (texto.equals(val.getTextContent().trim())) aBorrar.add(val);
            }
            if (aBorrar.isEmpty()) return null;

            for (Element val : aBorrar) {
                org.w3c.dom.Node parent = val.getParentNode();
                if (parent != null) parent.removeChild(val);
            }

            Transformer transformer = TransformerFactory.newInstance().newTransformer();
            transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
            transformer.setOutputProperty(OutputKeys.INDENT, "no");
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            transformer.transform(new DOMSource(doc), new StreamResult(out));
            return out.toByteArray();

        } catch (Exception e) {
            System.err.println("[SERVER] dropValsConTexto falló: " + e.getMessage());
            return null;
        }
    }

    /**
     * Tamaño de un arreglo deducido del nombre de su tipo, que suele traerlo embebido
     * (patrón {@code ARRAY_of_N_}). Devuelve 0 si no se puede deducir.
     *
     * Portado del simulador; ver HALLAZGOS_DESDE_EL_SIMULADOR.md, hallazgo 7.
     */
    private int deducirCountDelTipo(String typeId) {
        if (typeId == null) return 0;
        java.util.regex.Matcher m =
                java.util.regex.Pattern.compile("ARRAY_of_(\\d+)_").matcher(typeId);
        if (!m.find()) return 0;
        try { return Integer.parseInt(m.group(1)); }
        catch (NumberFormatException e) { return 0; }
    }

    /**
     * Quita los &lt;Val&gt; sin contenido.
     *
     * Un &lt;Val/&gt; vacío hace que la librería intente convertir "" al tipo del atributo y aborte
     * la carga entera. Quitarlo equivale a que el DAI no declare valor inicial —que es lo que
     * el archivo quiere decir— y el atributo queda con el valor por defecto de su tipo.
     *
     * Portado del simulador; ver HALLAZGOS_DESDE_EL_SIMULADOR.md, hallazgo 3.
     */
    private int dropEmptyVals(Document doc) {
        NodeList vals = doc.getElementsByTagNameNS("*", "Val");
        if (vals.getLength() == 0) vals = doc.getElementsByTagName("Val");

        // NodeList es viva: hay que juntar primero y borrar después.
        List<Element> aBorrar = new ArrayList<>();
        for (int i = 0; i < vals.getLength(); i++) {
            Element val = (Element) vals.item(i);
            String texto = val.getTextContent();
            if (texto == null || texto.trim().isEmpty()) aBorrar.add(val);
        }
        for (Element val : aBorrar) {
            org.w3c.dom.Node parent = val.getParentNode();
            if (parent != null) parent.removeChild(val);
        }
        return aBorrar.size();
    }

    /**
     * Deja el atributo max de RptEnabled dentro del rango que la librería exige (1..99).
     *
     * Detalle que cuesta encontrar: el atributo culpable está en &lt;RptEnabled&gt;, NO en
     * &lt;ReportControl&gt;. Parchear ReportControl no cambia nada. Un max de 0 significa que
     * ningún cliente puede habilitar ese bloque de reporte, así que corregirlo a 1 no pierde
     * nada que el archivo quisiera expresar.
     *
     * Portado del simulador; ver HALLAZGOS_DESDE_EL_SIMULADOR.md, hallazgo 4.
     */
    private int patchReportControlMax(Document doc) {
        NodeList rcs = doc.getElementsByTagNameNS("*", "ReportControl");
        if (rcs.getLength() == 0) rcs = doc.getElementsByTagName("ReportControl");

        int patched = 0;
        for (int i = 0; i < rcs.getLength(); i++) {
            Element rc = (Element) rcs.item(i);

            Element rptEnabled = null;
            org.w3c.dom.NodeList children = rc.getChildNodes();
            for (int j = 0; j < children.getLength(); j++) {
                org.w3c.dom.Node child = children.item(j);
                if (child.getNodeType() == org.w3c.dom.Node.ELEMENT_NODE
                        && "RptEnabled".equals(child.getLocalName() != null
                                ? child.getLocalName() : child.getNodeName())) {
                    rptEnabled = (Element) child;
                    break;
                }
            }

            if (rptEnabled == null) {
                String nsUri = rc.getNamespaceURI();
                rptEnabled = (nsUri != null && !nsUri.isEmpty())
                        ? doc.createElementNS(nsUri, "RptEnabled")
                        : doc.createElement("RptEnabled");
                rptEnabled.setAttribute("max", "1");
                rc.appendChild(rptEnabled);
                patched++;
                continue;
            }

            int max = 0;
            try {
                String raw = rptEnabled.getAttribute("max").trim();
                if (!raw.isEmpty()) max = Integer.parseInt(raw);
            } catch (NumberFormatException ignored) {}

            if (max < 1 || max > 99) {
                rptEnabled.setAttribute("max", "1");
                patched++;
            }
        }
        return patched;
    }

    /**
     * Completa los EnumType a los que les faltan valores que el propio documento usa.
     *
     * La versión anterior comparaba por ORDINAL —"¿este EnumType ya define el ord 1?"— y eso
     * no cubre el caso más común en archivos reales. Verificado sobre el bytecode de
     * SclParser, no sobre el mensaje de error: para resolver un &lt;Val&gt; recorre los EnumVal
     * comparando contra EnumVal.getId(), o sea el TEXTO del elemento, y usa el ord del que
     * coincida. No hay fallback por ordinal. Entonces un archivo cuyos EnumVal son etiquetas
     * ("on", "blocked") y cuyos DAI traen &lt;Val&gt;1&lt;/Val&gt; seguía sin cargar: el ordinal 1 ya
     * estaba definido —como "on"— así que el parche lo salteaba.
     *
     * Ahora se compara por texto. Y hay una segunda mitad: los valores SIMBÓLICOS. Un
     * EnumType truncado puede no declarar "status-only" aunque el documento lo use cientos de
     * veces. Para sintetizarlo hace falta su ordinal y no se puede inventar —el ord del
     * EnumVal que coincide ES el valor que se guarda—, así que se aprende del propio
     * documento recorriendo todos los EnumVal de todos los EnumType.
     *
     * Dos salvaguardas, sin las cuales esto haría daño:
     *   - un texto que aparezca con ordinales CONTRADICTORIOS en distintos EnumType se
     *     descarta: sin ordinal unívoco no se puede sintetizar nada correcto;
     *   - sólo se sintetizan textos que el documento defina en algún lado. Los demás textos
     *     no numéricos que viven en &lt;Val&gt; ("IEC 61850-7-4:2007", "false", marcas de tiempo)
     *     pertenecen a atributos que no son enumerados y no hay que tocarlos.
     *
     * Portado del simulador de IED para Android, donde se probó contra 72 archivos reales de
     * ocho fabricantes. Ver HALLAZGOS_DESDE_EL_SIMULADOR.md, hallazgos 1 y 1b.
     */
    private int patchMissingEnumOrdinals(Document doc) {
        NodeList enumTypes = doc.getElementsByTagNameNS("*", "EnumType");
        if (enumTypes.getLength() == 0) enumTypes = doc.getElementsByTagName("EnumType");
        if (enumTypes.getLength() == 0) return 0;

        // Paso 1: aprender del documento qué ordinal le corresponde a cada texto.
        Map<String, String> textoAOrd = new HashMap<>();
        Set<String> ambiguos = new HashSet<>();
        for (int i = 0; i < enumTypes.getLength(); i++) {
            org.w3c.dom.NodeList children = enumTypes.item(i).getChildNodes();
            for (int j = 0; j < children.getLength(); j++) {
                org.w3c.dom.Node child = children.item(j);
                if (child.getNodeType() != org.w3c.dom.Node.ELEMENT_NODE) continue;
                String ord = ((Element) child).getAttribute("ord").trim();
                if (ord.isEmpty()) continue;
                String texto = child.getTextContent().trim();
                if (texto.isEmpty()) continue;
                String previo = textoAOrd.put(texto, ord);
                if (previo != null && !previo.equals(ord)) ambiguos.add(texto);
            }
        }
        for (String a : ambiguos) textoAOrd.remove(a);

        // Paso 2: juntar los textos usados en <Val> para los que se conoce un ordinal.
        // Un texto numérico es su propio ordinal; uno simbólico sólo sirve si el documento
        // lo define en algún lado.
        Map<String, String> usados = new LinkedHashMap<>();
        NodeList valNodes = doc.getElementsByTagNameNS("*", "Val");
        if (valNodes.getLength() == 0) valNodes = doc.getElementsByTagName("Val");
        for (int i = 0; i < valNodes.getLength(); i++) {
            String texto = valNodes.item(i).getTextContent().trim();
            if (texto.isEmpty() || usados.containsKey(texto)) continue;
            try {
                Integer.parseInt(texto);
                usados.put(texto, texto);
            } catch (NumberFormatException e) {
                String ord = textoAOrd.get(texto);
                if (ord != null) usados.put(texto, ord);
            }
        }
        if (usados.isEmpty()) return 0;

        // Paso 3: completar cada EnumType con los textos que le falten.
        int patchCount = 0;
        for (int i = 0; i < enumTypes.getLength(); i++) {
            Element enumType = (Element) enumTypes.item(i);
            String nsUri = enumType.getNamespaceURI();

            // Textos ya presentes, que es por lo que la librería busca. Y de paso el mayor
            // ordinal que este EnumType ya declara, que hace falta para no ensancharlo.
            Set<String> definedTexts = new HashSet<>();
            boolean yaEsAncho = false;
            org.w3c.dom.NodeList children = enumType.getChildNodes();
            for (int j = 0; j < children.getLength(); j++) {
                org.w3c.dom.Node child = children.item(j);
                if (child.getNodeType() == org.w3c.dom.Node.ELEMENT_NODE) {
                    definedTexts.add(child.getTextContent().trim());
                    String o = ((Element) child).getAttribute("ord").trim();
                    if (!o.isEmpty()) {
                        try { if (!cabeEnByte(Integer.parseInt(o))) yaEsAncho = true; }
                        catch (NumberFormatException ignore) {}
                    }
                }
            }

            for (Map.Entry<String, String> e : usados.entrySet()) {
                if (definedTexts.contains(e.getKey())) continue;
                // NO ensanchar el EnumType. SclParser elige el ancho del entero según el rango
                // de ordinales, y la propia librería lee ctlModel con un instanceof BdaInt8 al
                // atender un mando: verificado en el bytecode de ServerAssociation. Si el
                // parche mete un ordinal grande, el atributo pasa a BdaInt16, la librería no lo
                // reconoce y responde "ctlModel is not set" — o sea que el parche que existe
                // para que el archivo CARGUE terminaba rompiendo el MANDO.
                //
                // Los ordinales de los enumerados de IEC 61850 son chicos. Los <Val> grandes
                // del documento —contadores, tiempos, un 1000000 medido en un archivo real—
                // pertenecen a atributos que no son enumerados, así que descartarlos no pierde
                // ningún caso legítimo. Si el EnumType YA declara un ordinal fuera del byte,
                // entonces ya es ancho y agregar no cambia nada: ahí no se filtra.
                if (!yaEsAncho && !cabeEnByte(e.getValue())) continue;
                // El ord va aunque ya esté tomado por una etiqueta: el ord del EnumVal que
                // coincide por texto es el que termina siendo el valor, así que con
                // cualquier otro se guardaría un valor equivocado. Quedan dos EnumVal con el
                // mismo ord y distinto texto ("on" y "1"), y el bucle de la librería los
                // tolera — devuelve el primero que coincida, y ambos dan el mismo ordinal.
                Element synth = (nsUri != null && !nsUri.isEmpty())
                    ? doc.createElementNS(nsUri, "EnumVal")
                    : doc.createElement("EnumVal");
                synth.setAttribute("ord", e.getValue());
                synth.setTextContent(e.getKey());
                enumType.appendChild(synth);
                patchCount++;
            }
        }
        return patchCount;
    }

    /**
     * Carga el modelo desde un archivo SCL (igual que la APK)
     */
    public boolean loadSclFile(String sclPath) {
        return loadSclFile(sclPath, 0); // Por defecto cargar el primer IED
    }

    /**
     * Carga el modelo desde un archivo SCL, seleccionando un IED específico
     */
    public boolean loadSclFile(String sclPath, int iedIndex) {
        try {
            System.out.println("[SERVER] Loading SCL file: " + sclPath);
            File sclFile = new File(sclPath);
            if (!sclFile.exists()) {
                System.err.println("[ERROR] File not found: " + sclPath);
                if (listener != null) listener.onError("File not found: " + sclPath);
                return false;
            }

            System.out.println("[SERVER] File size: " + sclFile.length() + " bytes");
            System.out.println("[SERVER] Parsing SCL (this may take a moment for large files)...");

            // Pre-procesar: expandir arrays SCL (SDO/DA/BDA con count > 1)
            String expandedPath = expandSclArrays(sclPath);
            File expandedFile = new File(expandedPath);

            // Parsear SCL. Tolerante, igual que getAvailableIEDs(): si las dos rutas no
            // descartaran lo mismo, el selector mostraría un IED que después no se puede
            // levantar.
            long startTime = System.currentTimeMillis();
            {
                List<ServerModel> models = parseSclTolerante(expandedFile);

                long parseTime = System.currentTimeMillis() - startTime;
                System.out.println("[SERVER] SCL parsed in " + parseTime + "ms");

                if (models == null || models.isEmpty()) {
                    System.err.println("[ERROR] No server models found in SCL file");
                    if (listener != null) listener.onError("No server models found in SCL file");
                    return false;
                }

                System.out.println("[SERVER] Found " + models.size() + " IED(s) in SCL file");

                // Seleccionar el IED especificado
                if (iedIndex >= 0 && iedIndex < models.size()) {
                    serverModel = models.get(iedIndex);
                    System.out.println("[SERVER] Selected IED index: " + iedIndex);
                } else {
                    serverModel = models.get(0);
                    System.out.println("[SERVER] Using first IED (index 0)");
                }

                // Guardar cache para futuras selecciones
                parsedModels = models;
                currentSclPath = sclPath;
                loadedIedIndex = iedIndex;
            }

            // Indexar atributos para actualizacion
            System.out.println("[SERVER] Indexing attributes...");
            indexAttributes(serverModel);

            System.out.println("[SERVER] Model loaded from: " + sclPath);
            System.out.println("[SERVER] LDs found: " + serverModel.getChildren().size());

            // Mostrar información detallada del modelo para debugging
            debugPrintModelInfo(serverModel);

            return true;

        } catch (SclParseException e) {
            System.err.println("[ERROR] SCL parse error: " + e.getMessage());
            e.printStackTrace();
            if (listener != null) listener.onError("SCL parse error: " + e.getMessage());
            return false;
        } catch (IOException e) {
            System.err.println("[ERROR] IO error: " + e.getMessage());
            e.printStackTrace();
            if (listener != null) listener.onError("IO error: " + e.getMessage());
            return false;
        } catch (RuntimeException e) {
            // La libreria lanza excepciones NO declaradas ante ciertos archivos validos. El
            // caso conocido: el atributo count de un SDO/DA/BDA puede ser el nombre de otro DA
            // —array de tamano dinamico, permitido por IEC 61850-6— y SclParser le hace
            // Integer.parseInt, con lo que sale una NumberFormatException. Sin esta rama se
            // propaga fuera del metodo y tumba al llamador en vez de devolver false.
            //
            // Se informa como fallo de PROCESAMIENTO y no como archivo invalido: el archivo
            // puede estar perfectamente bien y ser la libreria la que no lo contempla. Es el
            // mismo criterio con el que el comparador SCL dejo de repetir el texto crudo del
            // parser, y con el que las notas de la v4.12 encuadraron la FC fuera de catalogo.
            System.err.println("[ERROR] SCL processing error: " + e);
            e.printStackTrace();
            if (listener != null) {
                listener.onError("SCL processing error: " + e.getClass().getSimpleName()
                        + (e.getMessage() != null ? ": " + e.getMessage() : ""));
            }
            return false;
        }
    }

    /**
     * Retorna el número de IEDs disponibles en el último archivo parseado
     */
    public int getIEDCount() {
        return parsedModels != null ? parsedModels.size() : 0;
    }

    /**
     * Retorna el ServerModel fusionado para el IED en el índice dado.
     * Debe llamarse después de getAvailableIEDs() para que mergedModels esté poblado.
     */
    public ServerModel getMergedModel(int index) {
        if (currentSclPath == null) return null;
        try {
            return modeloDelIed(currentSclPath, index);
        } catch (Exception e) {
            System.err.println("[SERVER] Error cargando el IED " + index + ": " + e);
            return null;
        }
    }

    /**
     * Carga el modelo desde un InputStream
     */
    public boolean loadSclStream(InputStream inputStream) {
        try {
            List<ServerModel> models = SclParser.parse(inputStream);

            if (models == null || models.isEmpty()) {
                System.err.println("[ERROR] No server models found");
                return false;
            }

            serverModel = models.get(0);
            indexAttributes(serverModel);

            System.out.println("[SERVER] Model loaded from stream");
            return true;

        } catch (SclParseException e) {
            System.err.println("[ERROR] SCL parse error: " + e.getMessage());
            return false;
        } catch (RuntimeException e) {
            // Misma razon que en loadSclFile: la libreria puede lanzar excepciones no
            // declaradas ante archivos validos, y sin esta rama se propagan al llamador.
            System.err.println("[ERROR] SCL processing error: " + e);
            return false;
        }
    }

    /**
     * Indexa los atributos del modelo para actualizacion posterior
     */
    private void indexAttributes(ServerModel model) {
        attributeRefs.clear();

        for (ModelNode ld : model.getChildren()) {
            indexNode(ld, "");
        }

        System.out.println("[SERVER] Attributes indexed: " + attributeRefs.size());
    }

    private void indexNode(ModelNode node, String prefix) {
        String ref = prefix.isEmpty() ? node.getName() : prefix + "." + node.getName();

        if (node instanceof BasicDataAttribute) {
            attributeRefs.put(ref, (BasicDataAttribute) node);
        }

        // Null check - some nodes return null instead of empty collection
        Collection<ModelNode> children = node.getChildren();
        if (children != null) {
            for (ModelNode child : children) {
                indexNode(child, ref);
            }
        }
    }

    /**
     * Modelo del equipo físico, el valor de LPHD.PhyNam.model del modelo cargado (primer LD que
     * lo tenga con valor). "" si el SCL no lo trae.
     */
    public String modeloFisico() {
        if (serverModel == null || serverModel.getChildren() == null) return "";
        for (ModelNode ld : serverModel.getChildren()) {
            if (ld.getChildren() == null) continue;
            for (ModelNode ln : ld.getChildren()) {
                if (!ln.getName().contains("LPHD")) continue;
                ModelNode phyNam = ln.getChild("PhyNam");
                if (phyNam == null) continue;
                ModelNode model = phyNam.getChild("model");
                if (model instanceof BasicDataAttribute) {
                    String v = ValorBda.texto((BasicDataAttribute) model);
                    if (v != null && !v.isBlank()) return v.trim();
                }
            }
        }
        return "";
    }

    /**
     * Inyecta los atributos de la placa del IED (del XML del SCL) en los nodos FC=DC del modelo
     * servido, para que clientes que lean LLN0.NamPlt via MMS obtengan los datos reales.
     * Se llama tras cargar el SCL y antes de iniciar el servidor.
     *
     * @param vendor    atributo manufacturer del elemento IED
     * @param type      atributo type del elemento IED
     * @param configRev atributo configVersion del elemento IED
     */
    public void injectNameplate(String vendor, String type, String configRev) {
        if (serverModel == null || serverModel.getChildren() == null) return;
        // Recorrer todos los LDs buscando LLN0 → NamPlt → vendor/d/configRev
        for (ModelNode ld : serverModel.getChildren()) {
            if (ld.getChildren() == null) continue;
            for (ModelNode ln : ld.getChildren()) {
                if (!"LLN0".equals(ln.getName())) continue;
                if (ln.getChildren() == null) continue;
                for (ModelNode doNode : ln.getChildren()) {
                    if (!"NamPlt".equals(doNode.getName())) continue;
                    if (doNode.getChildren() == null) continue;
                    for (ModelNode da : doNode.getChildren()) {
                        if (!(da instanceof BdaVisibleString)) continue;
                        BdaVisibleString bda = (BdaVisibleString) da;
                        String n = da.getName();
                        String val = null;
                        if ("vendor".equals(n))    val = vendor;
                        else if ("d".equals(n))    val = type;
                        else if ("configRev".equals(n) && configRev != null && !configRev.isEmpty()) val = configRev;
                        if (val != null && !val.isEmpty()) {
                            bda.setValue(val.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                            System.out.println("[Nameplate] " + ld.getName() + "/LLN0.NamPlt." + n + " = " + val);
                        }
                    }
                }
            }
        }
    }

    /**
     * Fixes relative DataSet references in RCBs to full MMS references.
     * SclParser stores datSet="TestDS" but iec61850bean server needs
     * "TestIEDLD0/LLN0$TestDS" to match the DataSet when setValues() is called.
     */
    private void fixRcbDataSetReferences(ServerModel model) {
        // Log actual DataSet keys in the model
        System.out.println("[RCB] DataSets in model:");
        for (com.beanit.iec61850bean.DataSet ds : model.getDataSets()) {
            System.out.println("[RCB]   key candidate: " + ds.getReferenceStr());
        }
        for (ModelNode ld : model.getChildren()) {
            for (ModelNode ln : ld.getChildren()) {
                for (ModelNode child : ln.getChildren()) {
                    if (!(child instanceof com.beanit.iec61850bean.Urcb) &&
                        !(child instanceof com.beanit.iec61850bean.Brcb)) continue;
                    com.beanit.iec61850bean.Rcb rcb = (com.beanit.iec61850bean.Rcb) child;
                    if (rcb.getDatSet() == null) continue;
                    String dsRef = rcb.getDatSet().getStringValue();
                    if (dsRef == null || dsRef.isEmpty()) continue;
                    // Already full reference (contains "/" and "$")
                    if (dsRef.contains("/") && dsRef.contains("$")) continue;
                    // Already full reference with "." notation
                    if (dsRef.contains("/") && dsRef.contains(".")) continue;
                    String fullRef = ld.getName() + "/" + ln.getName() + "$" + dsRef;
                    rcb.getDatSet().setValue(fullRef.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    System.out.println("[RCB] DataSet ref fixed: " + dsRef + " -> " + fullRef);
                }
            }
        }
    }

    /**
     * Inicia el servidor (igual que la APK)
     */
    public boolean start(int port) {
        if (running) {
            System.out.println("[WARN] Server already running");
            return true;
        }

        if (serverModel == null) {
            System.err.println("[ERROR] No model loaded");
            if (listener != null) listener.onError("No model loaded");
            return false;
        }

        this.port = port;

        try {
            // Fix relative DataSet refs in RCBs before starting (e.g. "TestDS" -> "TestIEDLD0/LLN0$TestDS")
            fixRcbDataSetReferences(serverModel);

            // Mismo arranque que el IEDsimulatorPRO: Mod/Beh/Health con valores válidos (un 0
            // de archivo es "sin configurar") y el proceso en un estado operable —sin
            // posiciones en intermedio, con calidad buena y con las banderas que habilitan la
            // maniobra—, ANTES de crear el ServerSap, para que el primer cliente ya lea un
            // modelo que se puede maniobrar.
            com.iednavigator.mando.Sustitucion.limpiar();
            com.iednavigator.mando.EstadoLocal.inicializarModoYSalud(serverModel);
            com.iednavigator.mando.EstadoLocal.derivarComportamiento(serverModel);
            com.iednavigator.mando.EstadoLocal.olvidarSimulacion();
            com.iednavigator.mando.EstadoLocal.normalizar(serverModel, new ArrayList<BasicDataAttribute>());

            // Crear ServerSap igual que la APK: (port, backlog, bindAddress, model, socketFactory)
            serverSap = new ServerSap(port, 0, null, serverModel, null);

            // Iniciar escucha pasando this como ServerEventListener
            serverSap.startListening(this);

            running = true;
            System.out.println("[SERVER] Server started on port " + port);

            if (listener != null) listener.onServerStarted(port);

            return true;

        } catch (IOException e) {
            System.err.println("[ERROR] Error starting server: " + e.getMessage());
            if (listener != null) listener.onError("Error starting server: " + e.getMessage());
            return false;
        }
    }

    /**
     * Detiene el servidor
     */
    public void stop() {
        if (serverSap != null) {
            serverSap.stop();
            serverSap = null;
        }
        running = false;
        System.out.println("[SERVER] Server stopped");

        if (listener != null) listener.onServerStopped();
    }

    public boolean isRunning() {
        return running;
    }

    public ServerModel getServerModel() {
        return serverModel;
    }

    /** Ruta del archivo SCL cargado (original, sin expandir). */
    public String getSclPath() { return currentSclPath; }

    /** Índice del IED cargado (para SclFileProcessor.parseIEDByIndex). */
    public int getLoadedIedIndex() { return loadedIedIndex; }

    /**
     * Actualiza un valor en el modelo (igual que la APK)
     */
    public boolean setDataValue(String nodeRef, String value) {
        if (serverModel == null) {
            System.err.println("[WARN] Cannot set value - no model loaded");
            return false;
        }

        try {
            // Extraer FC de la referencia si existe
            Fc fc = extractFc(nodeRef);
            String cleanRef = cleanReference(nodeRef);

            System.out.println("[SERVER] Setting: " + cleanRef + " [" + fc + "] = " + value);

            ModelNode node = serverModel.findModelNode(cleanRef, fc);

            // Si no se encuentra, probar con otros FCs
            if (node == null) {
                Fc[] fcsToTry = {Fc.ST, Fc.MX, Fc.CO, Fc.CF, Fc.SP, Fc.SG};
                for (Fc tryFc : fcsToTry) {
                    if (tryFc != fc) {
                        node = serverModel.findModelNode(cleanRef, tryFc);
                        if (node != null) {
                            fc = tryFc;
                            break;
                        }
                    }
                }
            }

            if (node instanceof BasicDataAttribute) {
                BasicDataAttribute bda = (BasicDataAttribute) node;

                // Notificar a clientes via reports (solo si el servidor está activo)
                // setValues() requires BDAs from getModelCopy() (which have mirror→original).
                // Passing original BDAs directly causes NPE (mirror=null on originals).
                if (running && serverSap != null) {
                    try {
                        // Get a fresh copy; its BDAs have mirror pointing to the originals
                        com.beanit.iec61850bean.ServerModel copyModel = serverSap.getModelCopy();
                        BasicDataAttribute copyBda = (BasicDataAttribute) copyModel.findModelNode(cleanRef, fc);
                        if (copyBda != null) {
                            // Set new value on COPY (setValues compares copy vs original to detect change)
                            setBasicDataAttributeValue(copyBda, value);
                            List<BasicDataAttribute> changedData = new ArrayList<>();
                            changedData.add(copyBda);
                            // Un dato sustituido no cambia lo publicado: se guarda como proceso
                            changedData = com.iednavigator.mando.Sustitucion.filtrarProceso(changedData);
                            if (changedData.isEmpty()) {
                                String aviso = "[SERVER] " + cleanRef + " esta sustituido: el valor queda como valor de proceso";
                                System.out.println(aviso);
                                if (listener != null) listener.onLog(aviso);
                                return true;
                            }
                            serverSap.setValues(changedData);
                            System.out.println("[SERVER] Clients notified via reports for " + cleanRef);
                        } else {
                            // Fallback: update original directly (no report)
                            setBasicDataAttributeValue(bda, value);
                        }
                    } catch (Exception e) {
                        System.out.println("[SERVER] setValues error: " + e.getClass().getSimpleName() + ": " + e.getMessage());
                        setBasicDataAttributeValue(bda, value);
                    }
                } else {
                    setBasicDataAttributeValue(bda, value);
                }

                String newValue = ValorBda.texto(bda);
                System.out.println("[SERVER] Value set: " + cleanRef + " [" + fc + "] = " + newValue);

                // Editar un Mod a mano tambien cambia el Beh del LD (IEC 61850-7-4, anexo A).
                if (cleanRef.endsWith(".Mod.stVal") && cleanRef.indexOf('/') > 0) {
                    publicarCambiosDeMando(com.iednavigator.mando.EstadoLocal.recalcularComportamiento(
                            serverModel, cleanRef.substring(0, cleanRef.indexOf('/')), null));
                }

                return true;
            } else {
                System.err.println("[ERROR] Node not found: " + cleanRef);
                return false;
            }

        } catch (Exception e) {
            System.err.println("[ERROR] Setting value: " + e.getMessage());
            return false;
        }
    }

    private Fc extractFc(String nodeRef) {
        if (nodeRef.contains("$")) {
            String[] parts = nodeRef.split("\\$");
            if (parts.length >= 2) {
                String lastPart = parts[parts.length - 1];
                Fc fc = tryParseFc(lastPart);
                if (fc != null) return fc;

                fc = tryParseFc(parts[1]);
                if (fc != null) return fc;
            }
        }
        return Fc.ST;
    }

    private Fc tryParseFc(String fcStr) {
        try {
            return Fc.valueOf(fcStr);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private String cleanReference(String nodeRef) {
        if (nodeRef.contains("$")) {
            String[] parts = nodeRef.split("\\$");
            String lastPart = parts[parts.length - 1];
            if (tryParseFc(lastPart) != null) {
                return parts[0];
            }

            if (parts.length >= 3) {
                StringBuilder sb = new StringBuilder(parts[0]);
                for (int i = 2; i < parts.length; i++) {
                    sb.append(".").append(parts[i]);
                }
                return sb.toString();
            }
        }
        return nodeRef;
    }

    /**
     * Establece valor en BDA (igual que la APK)
     */
    private void setBasicDataAttributeValue(BasicDataAttribute bda, String value) {
        try {
            if (bda instanceof BdaBoolean) {
                ((BdaBoolean) bda).setValue(Boolean.parseBoolean(value) || "1".equals(value));
            } else if (bda instanceof BdaInt8) {
                ((BdaInt8) bda).setValue(Byte.parseByte(value));
            } else if (bda instanceof BdaInt16) {
                ((BdaInt16) bda).setValue(Short.parseShort(value));
            } else if (bda instanceof BdaInt32) {
                ((BdaInt32) bda).setValue(Integer.parseInt(value));
            } else if (bda instanceof BdaInt64) {
                ((BdaInt64) bda).setValue(Long.parseLong(value));
            } else if (bda instanceof BdaFloat32) {
                ((BdaFloat32) bda).setFloat(Float.parseFloat(value));
            } else if (bda instanceof BdaFloat64) {
                ((BdaFloat64) bda).setDouble(Double.parseDouble(value));
            } else if (bda instanceof BdaVisibleString) {
                ((BdaVisibleString) bda).setValue(value);
            } else if (bda instanceof BdaDoubleBitPos) {
                setDbposValue((BdaDoubleBitPos) bda, value);
            } else if (bda instanceof BdaCheck) {
                BdaCheck check = (BdaCheck) bda;
                check.setSynchrocheck("true".equalsIgnoreCase(value) || "1".equals(value));
            } else if (bda instanceof BdaTapCommand) {
                setTapCommandValue((BdaTapCommand) bda, value);
            } else if (bda instanceof BdaInt8U) {
                try {
                    ((BdaInt8U) bda).setValue(Short.parseShort(value.trim()));
                } catch (NumberFormatException e2) {
                    System.err.println("[ERROR] BdaInt8U value must be integer: " + value);
                }
            } else if (bda instanceof BdaInt16U) {
                try {
                    ((BdaInt16U) bda).setValue(Integer.parseInt(value.trim()));
                } catch (NumberFormatException e2) {
                    System.err.println("[ERROR] BdaInt16U value must be integer: " + value);
                }
            }
        } catch (Exception e) {
            System.err.println("[ERROR] Setting value: " + e.getMessage());
        }
    }

    private void setDbposValue(BdaDoubleBitPos dbpos, String value) {
        try {
            String lowerValue = value.toLowerCase().trim();

            BdaDoubleBitPos.DoubleBitPos newPos;
            if (lowerValue.equals("off") || lowerValue.equals("01") || lowerValue.equals("1")) {
                newPos = BdaDoubleBitPos.DoubleBitPos.OFF;
            } else if (lowerValue.equals("on") || lowerValue.equals("10") || lowerValue.equals("2")) {
                newPos = BdaDoubleBitPos.DoubleBitPos.ON;
            } else if (lowerValue.equals("intermediate") || lowerValue.equals("00") || lowerValue.equals("0")) {
                newPos = BdaDoubleBitPos.DoubleBitPos.INTERMEDIATE_STATE;
            } else if (lowerValue.equals("bad") || lowerValue.equals("11") || lowerValue.equals("3")) {
                newPos = BdaDoubleBitPos.DoubleBitPos.BAD_STATE;
            } else {
                newPos = BdaDoubleBitPos.DoubleBitPos.INTERMEDIATE_STATE;
            }

            // Usar setValue con byte array directamente para evitar problemas con mirror
            byte[] bytes = new byte[1];
            switch (newPos) {
                case INTERMEDIATE_STATE: bytes[0] = 0x00; break;
                case OFF: bytes[0] = 0x40; break;  // 01 in MSB
                case ON: bytes[0] = (byte) 0x80; break;  // 10 in MSB
                case BAD_STATE: bytes[0] = (byte) 0xC0; break;  // 11 in MSB
            }
            dbpos.setValue(bytes);
            System.out.println("[SERVER] DoubleBitPos set to: " + newPos);
        } catch (Exception e) {
            System.err.println("[ERROR] Setting DoubleBitPos: " + e.getMessage());
        }
    }

    private void setTapCommandValue(BdaTapCommand tap, String value) {
        String lowerValue = value.toLowerCase().trim();

        if (lowerValue.equals("stop") || lowerValue.equals("0")) {
            tap.setTapCommand(BdaTapCommand.TapCommand.STOP);
        } else if (lowerValue.equals("lower") || lowerValue.equals("1")) {
            tap.setTapCommand(BdaTapCommand.TapCommand.LOWER);
        } else if (lowerValue.equals("higher") || lowerValue.equals("2")) {
            tap.setTapCommand(BdaTapCommand.TapCommand.HIGHER);
        } else if (lowerValue.equals("reserved") || lowerValue.equals("3")) {
            tap.setTapCommand(BdaTapCommand.TapCommand.RESERVED);
        }
    }

    /**
     * Obtiene un atributo por referencia
     */
    public BasicDataAttribute getAttribute(String reference) {
        return attributeRefs.get(reference);
    }

    /**
     * Obtiene todas las referencias de atributos
     */
    public Set<String> getAttributeReferences() {
        return attributeRefs.keySet();
    }

    public int getPort() {
        return port;
    }

    // ServerEventListener implementation

    @Override
    public void serverStoppedListening(ServerSap serverSap) {
        System.out.println("[SERVER] Server stopped listening");
        running = false;
        if (listener != null) listener.onServerStopped();
    }

    /**
     * Motor de mando del IEDsimulatorPRO (paquete com.iednavigator.mando). Decide cada SELECT,
     * OPERATE y CANCEL como un relé: modelo de control (los cuatro, incluido el SBO con seguridad
     * reforzada), autoridad local/bahía/estación/remoto, enclavamiento, sincronismo y modo de
     * prueba; mueve el aparato y arma la terminación del comando. El parche de ServerAssociation
     * manda el LastApplError de un rechazo y el CommandTermination.
     */
    private final com.iednavigator.mando.ControlEngine motorMando = new com.iednavigator.mando.ControlEngine();

    @Override
    public List<ServiceError> write(List<BasicDataAttribute> bdas) {
        System.out.println("[SERVER] Client writing " + bdas.size() + " values");

        com.iednavigator.mando.ControlEngine.Resultado ctl = motorMando.procesar(serverModel, bdas);
        if (ctl.eraControl) {
            if (ctl.error != null) {
                String aviso = "[SERVER] Mando RECHAZADO: " + ctl.error.getMessage();
                System.out.println(aviso);
                if (listener != null) listener.onLog(aviso);
                avisarMando("MMS", I18n.t("vint.evt.rechazado", ctl.error.getMessage()), false);
                // Un error por cada atributo escrito: la librería solo toma el rechazo si los
                // tamaños coinciden; con uno solo lo daría por exitoso y el mando se aplicaría.
                List<ServiceError> errores = new ArrayList<>();
                for (int i = 0; i < bdas.size(); i++) errores.add(ctl.error);
                return errores;
            }
            String aviso = "[SERVER] Mando aceptado: " + ctl.descripcion;
            System.out.println(aviso);
            if (listener != null) listener.onLog(aviso);
            avisarMando("MMS", ctl.descripcion, true);
            // Cómo termina el mando (en el acto, diferido o negativo): lo toma la asociación
            // apenas vuelve este write().
            com.iednavigator.mando.Terminacion.publicador = this::publicarCambiosDeMando;
            com.iednavigator.mando.Terminacion.anunciar(ctl.terminacion);
            if (!ctl.cambiados.isEmpty()) {
                final List<BasicDataAttribute> cambiados = ctl.cambiados;
                // setValues() no se puede llamar dentro de write(): la librería está a mitad de
                // la respuesta y la asociación se cae. Se publica en otro hilo.
                new Thread(() -> publicarCambiosDeMando(cambiados), "publicar-mando").start();
            }
            return null;
        }

        List<ServiceError> deSgcb = validarSgcb(bdas);
        if (deSgcb != null) return deSgcb;

        // Sustitución (IEC 61850-7-3, FC=SV): con subEna el dato publica subVal/subMag y subQ
        // marcada "substituted"; sin subEna vuelve el valor de proceso. Ver mando/Sustitucion.
        List<BasicDataAttribute> sustitucion =
                com.iednavigator.mando.Sustitucion.porEscritura(serverModel, bdas);
        if (!sustitucion.isEmpty()) {
            String aviso = "[SERVER] Sustitucion: " + sustitucion.size() + " atributo(s) publicados";
            System.out.println(aviso);
            if (listener != null) listener.onLog(aviso);
            new Thread(() -> publicarSinFiltro(sustitucion), "publicar-sustitucion").start();
        }

        for (BasicDataAttribute bda : bdas) {
            String ref = bda.getReference().toString();
            String value = ValorBda.texto(bda);
            System.out.println("[SERVER] Write: " + ref + " = " + value);

            if (listener != null) {
                listener.onClientWrite(ref, value);
            }
        }

        return null; // No errors
    }

    /**
     * Escrituras al bloque de grupos de ajuste (LLN0$SP$SGCB, IEC 61850-7-2 / 8-1), como un IED:
     * NumOfSG, LActTm y ResvTms son de solo lectura; ActSG va de 1 a NumOfSG y al cambiar
     * actualiza LActTm; EditSG va de 0 a NumOfSG. Devuelve un error por atributo si hay que
     * rechazar, o null si la escritura sigue su curso.
     *
     * El simulador guarda un solo juego de valores de ajuste: cambiar el grupo activo no cambia
     * los valores (se avisa en el registro).
     */
    private List<ServiceError> validarSgcb(List<BasicDataAttribute> bdas) {
        ServiceError error = null;
        List<BasicDataAttribute> lact = new ArrayList<>();
        for (BasicDataAttribute bda : bdas) {
            String ref = bda.getReference().toString();
            int k = ref.indexOf(".SGCB.");
            if (k < 0 || bda.getFc() != Fc.SP) continue;
            String campo = ref.substring(k + 6);
            String sgcb = ref.substring(0, k + 5);
            ModelNode numNodo = serverModel.findModelNode(sgcb + ".NumOfSG", Fc.SP);
            int num = numNodo instanceof BdaInt8U ? ((BdaInt8U) numNodo).getValue() : 1;
            int v = bda instanceof BdaInt8U ? ((BdaInt8U) bda).getValue() : -1;
            switch (campo) {
                case "NumOfSG": case "LActTm": case "ResvTms":
                    error = new ServiceError(ServiceError.ACCESS_VIOLATION, sgcb + "." + campo + " es de solo lectura");
                    break;
                case "ActSG":
                    if (v < 1 || v > num) {
                        error = new ServiceError(ServiceError.PARAMETER_VALUE_INAPPROPRIATE,
                                "ActSG " + v + " fuera de 1.." + num);
                    } else {
                        ModelNode t = serverModel.findModelNode(sgcb + ".LActTm", Fc.SP);
                        if (t instanceof BdaTimestamp) {
                            BdaTimestamp c = (BdaTimestamp) ((BdaTimestamp) t).copy();
                            c.setInstant(java.time.Instant.now());
                            lact.add(c);
                        }
                        String aviso = "[SERVER] Grupo de ajuste activo -> " + v
                                + " (el simulador guarda un solo juego de valores de ajuste)";
                        System.out.println(aviso);
                        if (listener != null) listener.onLog(aviso);
                    }
                    break;
                case "EditSG":
                    if (v < 0 || v > num) {
                        error = new ServiceError(ServiceError.PARAMETER_VALUE_INAPPROPRIATE,
                                "EditSG " + v + " fuera de 0.." + num);
                    }
                    break;
                default:
            }
        }
        if (error != null) {
            System.out.println("[SERVER] SGCB rechazado: " + error.getMessage());
            List<ServiceError> errores = new ArrayList<>();
            for (int i = 0; i < bdas.size(); i++) errores.add(error);
            return errores;
        }
        if (!lact.isEmpty()) {
            // setValues() no se puede llamar dentro de write(): se publica en otro hilo
            new Thread(() -> publicarCambiosDeMando(lact), "publicar-sgcb").start();
        }
        return null;
    }

    /**
     * Autoridad de mando de un LD (local, bahía, estación o remoto), como el selector del
     * frente del equipo. Cambia Loc/LocKey/LocSta en el modelo y lo publica. Devuelve false si
     * no hay modelo o el LD no existe.
     */
    public boolean ponerAutoridad(String ldName, com.iednavigator.mando.EstadoLocal.Autoridad autoridad) {
        if (serverModel == null) return false;
        List<BasicDataAttribute> c = com.iednavigator.mando.EstadoLocal.ponerAutoridad(serverModel, ldName, autoridad);
        if (c.isEmpty()) return false;
        publicarCambiosDeMando(c);
        return true;
    }

    /** Autoridad de mando actual de un LD. */
    public com.iednavigator.mando.EstadoLocal.Autoridad autoridadDe(String ldName) {
        return com.iednavigator.mando.EstadoLocal.autoridadDe(serverModel, ldName);
    }

    // ── Interruptor virtual: lo que usa el panel ─────────────────────────────

    /** Quien recibe los eventos de mando (MMS y panel), para el registro del panel. */
    public interface ObservadorMando {
        /** @param origen "MMS" o "Panel"; @param aceptado false si el mando se rechazó */
        void evento(String origen, String texto, boolean aceptado);
    }

    private final List<ObservadorMando> observadoresMando = new java.util.concurrent.CopyOnWriteArrayList<>();

    public void agregarObservadorMando(ObservadorMando o) { observadoresMando.add(o); }

    public void quitarObservadorMando(ObservadorMando o) { observadoresMando.remove(o); }

    void avisarMando(String origen, String texto, boolean aceptado) {
        for (ObservadorMando o : observadoresMando) {
            try { o.evento(origen, texto, aceptado); } catch (Exception ignorada) { }
        }
    }

    /** Aparatos de maniobra del modelo (posiciones de XCBR, XSWI, CSWI…), con su estado. */
    public List<com.iednavigator.mando.EstadoLocal.Objeto> listarAparatos() {
        if (serverModel == null) return new ArrayList<>();
        return com.iednavigator.mando.EstadoLocal.listarAparatos(serverModel);
    }

    /** Abre o cierra el aparato a pie de equipo (sin pasar por MMS) y lo publica. */
    public void maniobrarLocal(String ref, boolean cerrar) {
        ordenarAparato(ref, cerrar, "Panel");
    }

    private final java.util.concurrent.ScheduledExecutorService relojManiobra =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread h = new Thread(r, "maniobra-aparato");
                h.setDaemon(true);
                return h;
            });

    /**
     * Orden directa a las bobinas del aparato, sin pasar por el modelo de control: la del panel
     * (a pie de equipo) y la que llega por GOOSE (disparo o cierre de una protección). Respeta
     * las fallas del instructor igual que un mando por MMS: SF6 en bloqueo y resorte descargado
     * impiden la maniobra, una falla de mecanismo deja el aparato quieto, y las respuestas y
     * tiempos de maniobra lo hacen pasar por intermedio.
     *
     * @return true si el aparato empezó a moverse
     */
    public boolean ordenarAparato(String ref, boolean cerrar, String origen) {
        if (serverModel == null || ref == null) return false;
        com.iednavigator.mando.EstadoLocal.Sf6 gas = com.iednavigator.mando.EstadoLocal.sf6Para(serverModel, ref);
        if (gas == com.iednavigator.mando.EstadoLocal.Sf6.BLOQUEO) {
            avisarMando(origen, I18n.t("vint.evt.bloq.sf6", ref), false);
            return false;
        }
        if (cerrar && com.iednavigator.mando.EstadoLocal.resorteDescargadoPara(serverModel, ref)) {
            avisarMando(origen, I18n.t("vint.evt.bloq.resorte", ref), false);
            return false;
        }
        if (com.iednavigator.mando.EstadoLocal.fallaMecanismoPara(serverModel, ref, cerrar)) {
            avisarMando(origen, I18n.t(cerrar ? "vint.evt.falla.cierre" : "vint.evt.falla.apertura", ref), false);
            return false;
        }
        com.iednavigator.mando.EstadoLocal.Respuesta r = com.iednavigator.mando.EstadoLocal.respuestaPara(serverModel, ref);
        if (r == com.iednavigator.mando.EstadoLocal.Respuesta.TRABADO) {
            avisarMando(origen, I18n.t("vint.evt.trabado", ref), false);
            return false;
        }
        long ms = r == com.iednavigator.mando.EstadoLocal.Respuesta.LENTO
                ? com.iednavigator.mando.EstadoLocal.recorridoLentoMs
                : com.iednavigator.mando.EstadoLocal.tiempoManiobraMs(cerrar);
        if (r == com.iednavigator.mando.EstadoLocal.Respuesta.SIN_CABLEAR || ms > 0) {
            List<String> posiciones = new ArrayList<>();
            posiciones.add(ref);
            posiciones.addAll(com.iednavigator.mando.EstadoLocal.posicionesVinculadas(serverModel, ref));
            List<BasicDataAttribute> intermedio = new ArrayList<>();
            for (String p : posiciones) com.iednavigator.mando.EstadoLocal.aplicarIntermedio(serverModel, p, intermedio);
            publicarCambiosDeMando(intermedio);
            if (r == com.iednavigator.mando.EstadoLocal.Respuesta.SIN_CABLEAR) {
                avisarMando(origen, I18n.t("vint.evt.sincablear", ref), false);
                return true;
            }
            final long inicio = System.currentTimeMillis();
            relojManiobra.schedule(() -> {
                publicarCambiosDeMando(com.iednavigator.mando.EstadoLocal.maniobrar(serverModel, ref, cerrar));
                avisarMando(origen, I18n.t(cerrar ? "vint.evt.cerrado.en" : "vint.evt.abierto.en", ref,
                        String.valueOf(System.currentTimeMillis() - inicio)), true);
            }, ms, java.util.concurrent.TimeUnit.MILLISECONDS);
            return true;
        }
        publicarCambiosDeMando(com.iednavigator.mando.EstadoLocal.maniobrar(serverModel, ref, cerrar));
        avisarMando(origen, I18n.t(cerrar ? "vint.evt.cierre" : "vint.evt.apertura", ref), true);
        return true;
    }

    // Fallas del mecanismo y del gas, y tiempos de maniobra (paridad con un interruptor de práctica)

    public boolean fallaApertura(String ref) { return com.iednavigator.mando.EstadoLocal.fallaApertura(ref); }
    public boolean fallaCierre(String ref) { return com.iednavigator.mando.EstadoLocal.fallaCierre(ref); }
    public boolean resorteDescargado(String ref) { return com.iednavigator.mando.EstadoLocal.resorteDescargado(ref); }
    public com.iednavigator.mando.EstadoLocal.Sf6 sf6De(String ref) { return com.iednavigator.mando.EstadoLocal.sf6De(ref); }

    public void ponerFallaApertura(String ref, boolean falla) {
        com.iednavigator.mando.EstadoLocal.ponerFallaApertura(ref, falla);
        avisarMando("Panel", I18n.t(falla ? "vint.evt.f.apertura.si" : "vint.evt.f.apertura.no", ref), true);
    }

    public void ponerFallaCierre(String ref, boolean falla) {
        com.iednavigator.mando.EstadoLocal.ponerFallaCierre(ref, falla);
        avisarMando("Panel", I18n.t(falla ? "vint.evt.f.cierre.si" : "vint.evt.f.cierre.no", ref), true);
    }

    public void ponerResorteDescargado(String ref, boolean descargado) {
        if (serverModel == null) return;
        publicarCambiosDeMando(com.iednavigator.mando.EstadoLocal.ponerResorteDescargado(serverModel, ref, descargado));
        avisarMando("Panel", I18n.t(descargado ? "vint.evt.resorte.si" : "vint.evt.resorte.no", ref), true);
    }

    // Modo del IED, de un LD o de un LN (Mod), con el Beh derivado como en un relé

    /** Modo del IED (el de los LLN0 si coinciden), o null si no hay o difieren. */
    public Integer modoIed() {
        return com.iednavigator.mando.EstadoLocal.modoIed(serverModel);
    }

    /** Pone el mismo modo en el LLN0 de todos los LD. */
    public void ponerModoIed(int modo) {
        if (serverModel == null) return;
        publicarCambiosDeMando(com.iednavigator.mando.EstadoLocal.ponerModoIed(serverModel, modo));
        avisarMando("Panel", I18n.t("modo.evt.ied", textoModo(modo)), true);
    }

    /** Pone el modo de un LD ("LD/LLN0.Mod") o de un LN ("LD/LN.Mod"). */
    public boolean ponerModo(String modRef, int modo) {
        if (serverModel == null) return false;
        List<BasicDataAttribute> c = com.iednavigator.mando.EstadoLocal.ponerModo(serverModel, modRef, modo);
        if (c.isEmpty()) return false;
        publicarCambiosDeMando(c);
        avisarMando("Panel", I18n.t("modo.evt.nodo", modRef, textoModo(modo)), true);
        return true;
    }

    /** Valor de Mod.stVal o Beh.stVal de un nodo ("LD/LN.Mod"), o null si no lo declara. */
    public Integer valorEnum(String doRef) {
        if (serverModel == null) return null;
        ModelNode n = serverModel.findModelNode(doRef + ".stVal", Fc.ST);
        if (!(n instanceof BasicDataAttribute)) return null;
        try { return Integer.valueOf(ValorBda.texto((BasicDataAttribute) n).trim()); }
        catch (NumberFormatException e) { return null; }
    }

    public static String textoModo(int modo) {
        switch (modo) {
            case 1:  return I18n.t("modo.on");
            case 2:  return I18n.t("modo.bloqueado");
            case 3:  return I18n.t("modo.test");
            case 4:  return I18n.t("modo.test.bloqueado");
            case 5:  return I18n.t("modo.off");
            default: return String.valueOf(modo);
        }
    }

    public void ponerSf6(String ref, com.iednavigator.mando.EstadoLocal.Sf6 estado) {
        if (serverModel == null) return;
        publicarCambiosDeMando(com.iednavigator.mando.EstadoLocal.ponerSf6(serverModel, ref, estado));
        avisarMando("Panel", I18n.t("vint.evt.sf6", ref, textoSf6(estado)), true);
    }

    public static String textoSf6(com.iednavigator.mando.EstadoLocal.Sf6 s) {
        switch (s) {
            case ALARMA:  return I18n.t("vint.sf6.alarma");
            case BLOQUEO: return I18n.t("vint.sf6.bloqueo");
            default:      return I18n.t("vint.sf6.normal");
        }
    }

    public long tiempoAperturaMs() { return com.iednavigator.mando.EstadoLocal.tiempoAperturaMs; }
    public long tiempoCierreMs() { return com.iednavigator.mando.EstadoLocal.tiempoCierreMs; }
    public long tiempoFallaMs() { return com.iednavigator.mando.EstadoLocal.tiempoFallaMs; }
    public void ponerTiempoAperturaMs(long ms) { com.iednavigator.mando.EstadoLocal.tiempoAperturaMs = Math.max(0, ms); }
    public void ponerTiempoCierreMs(long ms) { com.iednavigator.mando.EstadoLocal.tiempoCierreMs = Math.max(0, ms); }
    public void ponerTiempoFallaMs(long ms) { com.iednavigator.mando.EstadoLocal.tiempoFallaMs = Math.max(0, ms); }

    // Tiempos de maniobra guardados entre sesiones (mismo nodo que el resto de la ventana del
    // interruptor virtual). Antes volvían a 100 ms al reiniciar y la maniobra parecía
    // instantánea. Solo los guarda la ventana (lo que elige el instructor): las pruebas fijan
    // sus tiempos con ponerTiempo*() sin pisar los del usuario.
    private static final java.util.prefs.Preferences PREFS_TIEMPOS =
            java.util.prefs.Preferences.userRoot().node("iednavigator/vint");
    static final String PREF_T_APERTURA = "tiempo.apertura.ms";
    static final String PREF_T_CIERRE = "tiempo.cierre.ms";
    static final String PREF_T_FALLA = "tiempo.falla.ms";

    /** Carga los tiempos guardados; sin guardar, quedan los actuales. Se llama al iniciar la app. */
    public void cargarTiemposManiobra() {
        try {
            ponerTiempoAperturaMs(PREFS_TIEMPOS.getLong(PREF_T_APERTURA, tiempoAperturaMs()));
            ponerTiempoCierreMs(PREFS_TIEMPOS.getLong(PREF_T_CIERRE, tiempoCierreMs()));
            ponerTiempoFallaMs(PREFS_TIEMPOS.getLong(PREF_T_FALLA, tiempoFallaMs()));
        } catch (RuntimeException e) {
            if (listener != null) listener.onLog("No se pudieron leer los tiempos de maniobra guardados: " + e.getMessage());
        }
    }

    /** Guarda los tiempos actuales para la próxima sesión. */
    public void guardarTiemposManiobra() {
        try {
            PREFS_TIEMPOS.putLong(PREF_T_APERTURA, tiempoAperturaMs());
            PREFS_TIEMPOS.putLong(PREF_T_CIERRE, tiempoCierreMs());
            PREFS_TIEMPOS.putLong(PREF_T_FALLA, tiempoFallaMs());
        } catch (RuntimeException e) {
            if (listener != null) listener.onLog("No se pudieron guardar los tiempos de maniobra: " + e.getMessage());
        }
    }

    /** Llave local del aparato: true = LOCAL (no acepta órdenes por comunicaciones). */
    public Boolean enLocal(String ref) {
        return serverModel == null ? null : com.iednavigator.mando.EstadoLocal.enLocal(serverModel, ref);
    }

    public void ponerLlave(String ref, boolean local) {
        if (serverModel == null) return;
        publicarCambiosDeMando(com.iednavigator.mando.EstadoLocal.ponerLlave(serverModel, ref, local));
        avisarMando("Panel", I18n.t("vint.evt.llave", ref, local ? "LOCAL" : "REMOTO"), true);
    }

    /** Cómo responde el aparato a un mando aceptado (normal, sin cablear, trabado, lento). */
    public com.iednavigator.mando.EstadoLocal.Respuesta respuestaDe(String ref) {
        return com.iednavigator.mando.EstadoLocal.respuestaDe(ref);
    }

    public void ponerRespuesta(String ref, com.iednavigator.mando.EstadoLocal.Respuesta r) {
        com.iednavigator.mando.EstadoLocal.ponerRespuesta(ref, r);
        avisarMando("Panel", I18n.t("vint.evt.respuesta", ref, textoRespuesta(r)), true);
    }

    /** Nombre de la respuesta del aparato en el idioma activo. */
    public static String textoRespuesta(com.iednavigator.mando.EstadoLocal.Respuesta r) {
        switch (r) {
            case SIN_CABLEAR: return I18n.t("vint.resp.sin_cablear");
            case TRABADO:     return I18n.t("vint.resp.trabado");
            case LENTO:       return I18n.t("vint.resp.lento");
            default:          return I18n.t("vint.resp.normal");
        }
    }

    public boolean sincronismoEnFalla(String ref) {
        return com.iednavigator.mando.EstadoLocal.sincronismoEnFalla(ref);
    }

    public void ponerSincronismo(String ref, boolean falla) {
        com.iednavigator.mando.EstadoLocal.ponerSincronismo(ref, falla);
        avisarMando("Panel", I18n.t(falla ? "vint.evt.sync.falla" : "vint.evt.sync.ok", ref), true);
    }

    /** Tiempo de recorrido de un aparato "lento", en ms (común a todos los aparatos). */
    public long tiempoRecorridoMs() { return com.iednavigator.mando.EstadoLocal.recorridoLentoMs; }

    public void ponerTiempoRecorridoMs(long ms) {
        com.iednavigator.mando.EstadoLocal.recorridoLentoMs = Math.max(0, ms);
    }

    /**
     * Fuerza la posición del aparato (intermedio o bad-state), como una falla de los contactos
     * auxiliares. Va por copia, como el motor, para que salga por los reportes.
     */
    public void forzarPosicion(String ref, BdaDoubleBitPos.DoubleBitPos pos) {
        if (serverModel == null) return;
        ModelNode st = serverModel.findModelNode(ref + ".stVal", Fc.ST);
        if (!(st instanceof BdaDoubleBitPos)) return;
        List<BasicDataAttribute> c = new ArrayList<>();
        BdaDoubleBitPos copia = ((BdaDoubleBitPos) st).copy();
        copia.setDoubleBitPos(pos);
        c.add(copia);
        ModelNode t = serverModel.findModelNode(ref + ".t", Fc.ST);
        if (t instanceof BdaTimestamp) {
            BdaTimestamp tc = (BdaTimestamp) ((BdaTimestamp) t).copy();
            tc.setCurrentTime();
            c.add(tc);
        }
        publicarCambiosDeMando(c);
        avisarMando("Panel", I18n.t("vint.evt.forzada", ref, pos.name()), true);
    }

    /** Calidad de la posición: inválida (true) o buena (false). */
    public void ponerCalidadInvalida(String ref, boolean invalida) {
        if (serverModel == null) return;
        ModelNode q = serverModel.findModelNode(ref + ".q", Fc.ST);
        if (!(q instanceof BdaQuality)) return;
        BdaQuality copia = ((BdaQuality) q).copy();
        copia.setValidity(invalida ? BdaQuality.Validity.INVALID : BdaQuality.Validity.GOOD);
        List<BasicDataAttribute> c = new ArrayList<>();
        c.add(copia);
        publicarCambiosDeMando(c);
        avisarMando("Panel", I18n.t(invalida ? "vint.evt.calidad.mala" : "vint.evt.calidad.buena", ref), true);
    }

    /**
     * Publica lo que movió un mando: escribe cada atributo en el modelo con setValues() —que es
     * lo que emite los reportes— y avisa a la ventana, que actualiza el árbol, el monitor y los
     * GOOSE que publican esos datos. Uno por uno: setValues() falla con un atributo que no está
     * en ningún DataSet, y eso no debe impedir publicar los demás.
     */
    /** Publica con setValues() un booleano que ya fue escrito directo en el modelo. */
    private boolean publicarBooleanoDirecto(ServerSap sap, BasicDataAttribute original) {
        if (!(original instanceof BdaBoolean)) return false;
        BdaBoolean b = (BdaBoolean) original;
        boolean nuevo = b.getValue();
        try {
            synchronized (serverModel) {
                b.setValue(!nuevo);
                BdaBoolean copia = (BdaBoolean) b.copy();
                copia.setValue(nuevo);
                List<BasicDataAttribute> uno = new ArrayList<>();
                uno.add(copia);
                sap.setValues(uno);
            }
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            if (b.getValue() != nuevo) b.setValue(nuevo);   // el modelo nunca queda con el valor viejo
        }
    }

    private void publicarCambiosDeMando(List<BasicDataAttribute> cambiados) {
        // Lo que el proceso cambia en un dato sustituido no sale: queda como valor de proceso
        publicarSinFiltro(com.iednavigator.mando.Sustitucion.filtrarProceso(cambiados));
    }

    private void publicarSinFiltro(List<BasicDataAttribute> cambiados) {
        ServerSap sap = serverSap;
        if (sap == null) return;
        for (BasicDataAttribute b : cambiados) {
            List<BasicDataAttribute> uno = new ArrayList<>();
            uno.add(b);
            try {
                sap.setValues(uno);
            } catch (NullPointerException sinCopia) {
                // El motor de mando escribe algunos booleanos (Loc, LocKey, EnaOpn...) directo en el
                // modelo y devuelve el atributo original; setValues() necesita una copia hecha con
                // copy() y solo emite el reporte si la copia difiere del modelo. Se repone un
                // instante el valor anterior y se publica el nuevo con una copia.
                if (!publicarBooleanoDirecto(sap, b)) {
                    System.out.println("[SERVER] setValues no pudo publicar " + b.getReference() + ": " + sinCopia);
                }
            } catch (Exception e) {
                System.out.println("[SERVER] setValues no pudo publicar " + b.getReference() + ": " + e);
            }
            if (listener != null) listener.onClientWrite(b.getReference().toString(), ValorBda.texto(b));
        }
    }

    /**
     * Imprime información detallada del modelo para debugging
     */
    private void debugPrintModelInfo(ServerModel model) {
        if (model == null) {
            System.out.println("[DEBUG] ServerModel is NULL!");
            return;
        }

        System.out.println("\n========== MODEL DEBUG INFO ==========");

        for (ModelNode ldNode : model.getChildren()) {
            LogicalDevice ld = (LogicalDevice) ldNode;
            System.out.println("[DEBUG] LD: " + ld.getName());

            int lnCount = 0;
            for (ModelNode lnNode : ld.getChildren()) {
                lnCount++;
                if (lnNode instanceof LogicalNode) {
                    LogicalNode ln = (LogicalNode) lnNode;
                    System.out.println("[DEBUG]   LN: " + ln.getName());

                    // Mostrar Reports (URCBs)
                    try {
                        Collection<Urcb> urcbs = ln.getUrcbs();
                        if (urcbs != null && !urcbs.isEmpty()) {
                            System.out.println("[DEBUG]     URCBs: " + urcbs.size());
                            for (Urcb urcb : urcbs) {
                                System.out.println("[DEBUG]       URCB: " + urcb.getName());
                            }
                        }
                    } catch (Exception e) {
                        // Ignorar si no hay URCBs
                    }

                    // Mostrar Reports (BRCBs)
                    try {
                        Collection<Brcb> brcbs = ln.getBrcbs();
                        if (brcbs != null && !brcbs.isEmpty()) {
                            System.out.println("[DEBUG]     BRCBs: " + brcbs.size());
                            for (Brcb brcb : brcbs) {
                                System.out.println("[DEBUG]       BRCB: " + brcb.getName());
                            }
                        }
                    } catch (Exception e) {
                        // Ignorar si no hay BRCBs
                    }
                }
            }
            System.out.println("[DEBUG]   Total LNs in LD: " + lnCount);
        }
        System.out.println("=======================================\n");
    }
}
