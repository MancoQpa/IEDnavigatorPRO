import com.iednavigator.IEC61850Server;
import com.iednavigator.mando.EstadoLocal;

import java.util.prefs.Preferences;

/**
 * Los tiempos de maniobra del interruptor virtual se guardan entre sesiones.
 *
 * Antes vivían solo en memoria (EstadoLocal) y volvían a 100 ms al reiniciar la app: la
 * maniobra parecía instantánea. Ahora la ventana los guarda en Preferences
 * (iednavigator/vint) y la app los carga al iniciar (IEC61850Server.cargarTiemposManiobra).
 *
 * La prueba guarda y restaura los valores del usuario.
 *
 * Uso:  java -cp "classes;lib\*;test" TestTiemposManiobra
 */
public class TestTiemposManiobra {

    private static int fallas = 0;
    static final Preferences P = Preferences.userRoot().node("iednavigator/vint");
    static final String[] CLAVES = {"tiempo.apertura.ms", "tiempo.cierre.ms", "tiempo.falla.ms"};

    static void chk(String titulo, boolean ok, String detalle) {
        if (!ok) fallas++;
        System.out.printf("%-56s %-22s %s%n", titulo, detalle, ok ? "OK" : "<<< FALLA");
    }

    public static void main(String[] args) throws Exception {
        String[] antes = new String[CLAVES.length];
        for (int i = 0; i < CLAVES.length; i++) antes[i] = P.get(CLAVES[i], null);
        try {
            IEC61850Server srv = new IEC61850Server();

            // 1) Sin nada guardado: quedan los de siempre
            for (String c : CLAVES) P.remove(c);
            srv.ponerTiempoAperturaMs(EstadoLocal.TIEMPO_MANIOBRA_POR_DEFECTO_MS);
            srv.ponerTiempoCierreMs(EstadoLocal.TIEMPO_MANIOBRA_POR_DEFECTO_MS);
            srv.ponerTiempoFallaMs(2000);
            srv.cargarTiemposManiobra();
            chk("sin guardar: 100 / 100 / 2000", srv.tiempoAperturaMs() == 100 && srv.tiempoCierreMs() == 100
                && srv.tiempoFallaMs() == 2000, tiempos(srv));

            // 2) Lo que elige el instructor se guarda...
            srv.ponerTiempoAperturaMs(450);
            srv.ponerTiempoCierreMs(780);
            srv.ponerTiempoFallaMs(3500);
            srv.guardarTiemposManiobra();
            P.flush();
            chk("guardados en Preferences", P.getLong(CLAVES[0], -1) == 450 && P.getLong(CLAVES[1], -1) == 780
                && P.getLong(CLAVES[2], -1) == 3500,
                P.getLong(CLAVES[0], -1) + " / " + P.getLong(CLAVES[1], -1) + " / " + P.getLong(CLAVES[2], -1));

            // 3) ...y vuelve en la sesión siguiente (memoria como recién iniciada)
            EstadoLocal.tiempoAperturaMs = EstadoLocal.TIEMPO_MANIOBRA_POR_DEFECTO_MS;
            EstadoLocal.tiempoCierreMs = EstadoLocal.TIEMPO_MANIOBRA_POR_DEFECTO_MS;
            EstadoLocal.tiempoFallaMs = 2000;
            new IEC61850Server().cargarTiemposManiobra();
            chk("al reiniciar: 450 / 780 / 3500", EstadoLocal.tiempoAperturaMs == 450
                && EstadoLocal.tiempoCierreMs == 780 && EstadoLocal.tiempoFallaMs == 3500, tiempos(srv));

            // 4) ponerTiempo*() sin la ventana (lo que hacen las pruebas) no toca lo guardado
            srv.ponerTiempoAperturaMs(30);
            chk("ponerTiempo* solo no guarda", P.getLong(CLAVES[0], -1) == 450, String.valueOf(P.getLong(CLAVES[0], -1)));

            // 5) Un valor negativo guardado a mano no rompe: queda en 0
            P.putLong(CLAVES[0], -5);
            srv.cargarTiemposManiobra();
            chk("negativo guardado: queda en 0", srv.tiempoAperturaMs() == 0, String.valueOf(srv.tiempoAperturaMs()));
        } finally {
            for (int i = 0; i < CLAVES.length; i++) {
                if (antes[i] == null) P.remove(CLAVES[i]); else P.put(CLAVES[i], antes[i]);
            }
            P.flush();
        }

        System.out.println(fallas == 0 ? "\nTODO BIEN" : "\n" + fallas + " FALLA(S)");
        System.exit(fallas == 0 ? 0 : 1);
    }

    static String tiempos(IEC61850Server s) {
        return s.tiempoAperturaMs() + " / " + s.tiempoCierreMs() + " / " + s.tiempoFallaMs();
    }
}
