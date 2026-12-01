package cl.duoc.siniestrofacil.ms_talleres.lambda;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.SQSBatchResponse;
import com.amazonaws.services.lambda.runtime.events.SQSEvent;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Funcion serverless (FaaS) "asignarTaller": consumidora de la cola SQS siniestrofacil-asignaciones.
 * <p>
 * Flujo: ms-denuncias registra una denuncia y publica un mensaje DENUNCIA_REGISTRADA en la cola.
 * SQS invoca esta funcion con un lote de mensajes; por cada uno se llama a la API de ms-talleres
 * (POST /api/v2/asignaciones, a traves de API Gateway con API key) para asignar automaticamente
 * un taller disponible. Antes de asignar, ms-talleres verifica en ms-polizas que el vehiculo tenga
 * poliza vigente.
 * <p>
 * Manejo de errores (respuesta parcial por lote, ReportBatchItemFailures):
 * <ul>
 *   <li>201 Created / 409 Conflict (ya asignada): el mensaje se da por procesado y se borra de la cola.</li>
 *   <li>Cualquier otro resultado (422 sin talleres con cupo o sin poliza vigente, 429 throttling,
 *       5xx o 503 si ms-polizas no responde, error de red,
 *       JSON invalido o datos rechazados con 400) se reporta como fallido: el mensaje vuelve a la cola
 *       y, tras 3 recepciones, SQS lo mueve a la cola de mensajes fallidos (DLQ). Asi ninguna denuncia
 *       se pierde en silencio: queda en la DLQ para revisarla o reprocesarla.</li>
 * </ul>
 * Si la denuncia llega sin descripcion se usa un texto por defecto, porque ms-talleres la exige.
 */
public class AsignacionSqsHandler implements RequestHandler<SQSEvent, SQSBatchResponse> {

    private static final String RUTA_ASIGNACIONES = "/api/v2/asignaciones";
    static final String DESCRIPCION_POR_DEFECTO = "Sin descripcion (denuncia registrada en ms-denuncias)";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private final String apiUrl;
    private final String apiKey;
    private final HttpClient httpClient;

    /** Constructor usado por AWS Lambda: lee la configuracion de las variables de entorno. */
    public AsignacionSqsHandler() {
        this(System.getenv("TALLERES_API_URL"), System.getenv("TALLERES_API_KEY"), HTTP_CLIENT);
    }

    /** Constructor para pruebas unitarias. */
    AsignacionSqsHandler(String apiUrl, String apiKey, HttpClient httpClient) {
        this.apiUrl = apiUrl;
        this.apiKey = apiKey;
        this.httpClient = httpClient;
    }

    @Override
    public SQSBatchResponse handleRequest(SQSEvent event, Context context) {
        List<SQSBatchResponse.BatchItemFailure> fallidos = new ArrayList<>();
        List<SQSEvent.SQSMessage> mensajes = event.getRecords() != null ? event.getRecords() : List.of();
        log(context, "Lote recibido desde SQS: " + mensajes.size() + " mensaje(s)");

        for (SQSEvent.SQSMessage mensaje : mensajes) {
            try {
                procesar(mensaje, context);
            } catch (MensajeFallido e) {
                log(context, "[FALLIDO] mensaje " + mensaje.getMessageId() + " (recepcion " + recepciones(mensaje)
                        + ", vuelve a la cola o pasa a la DLQ): " + e.getMessage());
                fallidos.add(new SQSBatchResponse.BatchItemFailure(mensaje.getMessageId()));
            }
        }
        log(context, "Lote terminado: " + (mensajes.size() - fallidos.size()) + " ok, " + fallidos.size() + " fallidos");
        return new SQSBatchResponse(fallidos);
    }

    private void procesar(SQSEvent.SQSMessage mensaje, Context context) throws MensajeFallido {
        if (apiUrl == null || apiUrl.isBlank()) {
            throw new MensajeFallido("La variable de entorno TALLERES_API_URL no esta configurada");
        }

        DenunciaRegistradaEvent denuncia;
        try {
            denuncia = JSON.readValue(mensaje.getBody(), DenunciaRegistradaEvent.class);
        } catch (RuntimeException e) {
            throw new MensajeFallido("no es un JSON valido: " + mensaje.getBody());
        }
        if (denuncia.folio() == null || denuncia.folio().isBlank()) {
            throw new MensajeFallido("no trae el folio de la denuncia: " + mensaje.getBody());
        }

        HttpResponse<String> respuesta = enviarAsignacion(denuncia);
        int status = respuesta.statusCode();

        if (status == 201 || status == 200) {
            log(context, "[OK] denuncia " + denuncia.folio() + " asignada: " + respuesta.body());
        } else if (status == 409) {
            log(context, "[OK] denuncia " + denuncia.folio() + " ya tenia un taller asignado");
        } else {
            throw new MensajeFallido("ms-talleres respondio " + status + " para la denuncia "
                    + denuncia.folio() + ": " + respuesta.body());
        }
    }

    private HttpResponse<String> enviarAsignacion(DenunciaRegistradaEvent denuncia) throws MensajeFallido {
        String descripcion = denuncia.descripcion() == null || denuncia.descripcion().isBlank()
                ? DESCRIPCION_POR_DEFECTO
                : denuncia.descripcion();
        Map<String, Object> cuerpo = new LinkedHashMap<>();
        cuerpo.put("folioDenuncia", denuncia.folio());
        cuerpo.put("patenteVehiculo", denuncia.patenteVehiculo());
        cuerpo.put("descripcionDanos", descripcion);
        cuerpo.put("comunaPreferida", denuncia.comuna());

        HttpRequest.Builder peticion = HttpRequest.newBuilder()
                .uri(URI.create(quitarBarraFinal(apiUrl) + RUTA_ASIGNACIONES))
                .timeout(Duration.ofSeconds(25))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(cuerpo)));
        if (apiKey != null && !apiKey.isBlank()) {
            peticion.header("x-api-key", apiKey);
        }

        try {
            return httpClient.send(peticion.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new MensajeFallido("No se pudo conectar con ms-talleres: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MensajeFallido("La llamada a ms-talleres fue interrumpida");
        }
    }

    private static String recepciones(SQSEvent.SQSMessage mensaje) {
        Map<String, String> atributos = mensaje.getAttributes();
        return atributos != null ? atributos.getOrDefault("ApproximateReceiveCount", "?") : "?";
    }

    private static String quitarBarraFinal(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static void log(Context context, String mensaje) {
        if (context != null && context.getLogger() != null) {
            context.getLogger().log(mensaje + "\n");
        } else {
            System.out.println(mensaje);
        }
    }

    /** El mensaje no se pudo procesar: vuelve a la cola y, tras 3 recepciones, SQS lo mueve a la DLQ. */
    static class MensajeFallido extends Exception {
        MensajeFallido(String mensaje) {
            super(mensaje);
        }
    }
}
