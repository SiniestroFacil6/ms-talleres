package cl.duoc.siniestrofacil.ms_talleres.lambda;

import cl.duoc.siniestrofacil.ms_talleres.service.AsignacionServiceImpl;
import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.SQSBatchResponse;
import com.amazonaws.services.lambda.runtime.events.SQSEvent;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Funcion serverless (FaaS) "asignarTaller": consumidora de la cola SQS siniestrofacil-asignaciones.
 * <p>
 * Flujo: ms-denuncias registra una denuncia y publica un mensaje DENUNCIA_REGISTRADA en la cola.
 * SQS invoca esta funcion con un lote de mensajes; por cada uno:
 * <ol>
 *   <li>Llama a ms-talleres (POST /api/v2/asignaciones, por API Gateway con API key). Antes de asignar,
 *       ms-talleres verifica en ms-polizas que el vehiculo tenga poliza vigente.</li>
 *   <li>Informa el resultado a ms-denuncias (PUT /api/v2/denuncias/folio/{folio}/estado, con su API key):
 *       ASIGNADA si se asigno taller, RECHAZADA si el vehiculo no tiene poliza vigente.</li>
 * </ol>
 * Manejo de resultados (respuesta parcial por lote, ReportBatchItemFailures):
 * <ul>
 *   <li>201 / 200 (asignada) o 409 (ya estaba asignada): denuncia ASIGNADA, mensaje procesado.</li>
 *   <li>422 por poliza no vigente: es un resultado de negocio, no un error. Denuncia RECHAZADA y el
 *       mensaje se da por procesado (no va a la DLQ).</li>
 *   <li>Cualquier otro resultado (422 sin talleres con cupo, 429, 5xx, 503 si ms-polizas no responde,
 *       error de red, JSON invalido, 400) se reporta como fallido: el mensaje vuelve a la cola y, tras
 *       3 recepciones, SQS lo mueve a la DLQ. Asi ninguna denuncia se pierde en silencio.</li>
 *   <li>Si ms-denuncias falla al actualizar el estado (5xx, 429, red) el mensaje tambien se reintenta.
 *       Es seguro: al repetirse, el POST responde 409 y el PUT vuelve a dejar el mismo estado.
 *       Si ms-denuncias responde 404 (el folio no existe alla) se registra y se da por procesado,
 *       porque reintentar no lo resolveria.</li>
 * </ul>
 * Si DENUNCIAS_API_URL no esta configurada, se asigna el taller pero no se notifica a ms-denuncias
 * (queda un aviso en el log). Si la denuncia llega sin descripcion se usa un texto por defecto.
 */
public class AsignacionSqsHandler implements RequestHandler<SQSEvent, SQSBatchResponse> {

    private static final String RUTA_ASIGNACIONES = "/api/v2/asignaciones";
    private static final String RUTA_ESTADO_DENUNCIA = "/api/v2/denuncias/folio/%s/estado?nuevoEstado=%s";
    static final String ESTADO_ASIGNADA = "ASIGNADA";
    static final String ESTADO_RECHAZADA = "RECHAZADA";
    static final String DESCRIPCION_POR_DEFECTO = "Sin descripcion (denuncia registrada en ms-denuncias)";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private final String apiUrl;
    private final String apiKey;
    private final String denunciasUrl;
    private final String denunciasKey;
    private final HttpClient httpClient;

    /** Constructor usado por AWS Lambda: lee la configuracion de las variables de entorno. */
    public AsignacionSqsHandler() {
        this(System.getenv("TALLERES_API_URL"), System.getenv("TALLERES_API_KEY"),
                System.getenv("DENUNCIAS_API_URL"), System.getenv("DENUNCIAS_API_KEY"), HTTP_CLIENT);
    }

    /** Constructor para pruebas unitarias, sin ms-denuncias configurado. */
    AsignacionSqsHandler(String apiUrl, String apiKey, HttpClient httpClient) {
        this(apiUrl, apiKey, null, null, httpClient);
    }

    /** Constructor para pruebas unitarias. */
    AsignacionSqsHandler(String apiUrl, String apiKey, String denunciasUrl, String denunciasKey,
                         HttpClient httpClient) {
        this.apiUrl = apiUrl;
        this.apiKey = apiKey;
        this.denunciasUrl = denunciasUrl;
        this.denunciasKey = denunciasKey;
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
            notificarDenuncias(denuncia.folio(), ESTADO_ASIGNADA, context);
        } else if (status == 409) {
            log(context, "[OK] denuncia " + denuncia.folio() + " ya tenia un taller asignado");
            notificarDenuncias(denuncia.folio(), ESTADO_ASIGNADA, context);
        } else if (status == 422 && esRechazoPorPoliza(respuesta.body())) {
            // Resultado de negocio: no se reintenta ni va a la DLQ
            log(context, "[RECHAZADA] denuncia " + denuncia.folio() + ": " + mensajeDeError(respuesta.body()));
            notificarDenuncias(denuncia.folio(), ESTADO_RECHAZADA, context);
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
        agregarApiKey(peticion, apiKey);
        return enviar(peticion.build(), "ms-talleres");
    }

    /** Actualiza el estado de la denuncia en ms-denuncias (ASIGNADA o RECHAZADA). */
    private void notificarDenuncias(String folio, String estado, Context context) throws MensajeFallido {
        if (denunciasUrl == null || denunciasUrl.isBlank()) {
            log(context, "[AVISO] DENUNCIAS_API_URL no esta configurada: no se informa a ms-denuncias que la denuncia "
                    + folio + " quedo " + estado);
            return;
        }
        String ruta = RUTA_ESTADO_DENUNCIA.formatted(URLEncoder.encode(folio, StandardCharsets.UTF_8), estado);
        HttpRequest.Builder peticion = HttpRequest.newBuilder()
                .uri(URI.create(quitarBarraFinal(denunciasUrl) + ruta))
                .timeout(Duration.ofSeconds(25))
                .PUT(HttpRequest.BodyPublishers.noBody());
        agregarApiKey(peticion, denunciasKey);

        HttpResponse<String> respuesta = enviar(peticion.build(), "ms-denuncias");
        int status = respuesta.statusCode();
        if (status >= 200 && status < 300) {
            log(context, "[OK] ms-denuncias: denuncia " + folio + " -> " + estado);
        } else if (status == 404) {
            log(context, "[AVISO] ms-denuncias no tiene la denuncia " + folio + " (404): no se actualiza su estado");
        } else {
            throw new MensajeFallido("ms-denuncias respondio " + status + " al marcar la denuncia " + folio
                    + " como " + estado + ": " + respuesta.body());
        }
    }

    private HttpResponse<String> enviar(HttpRequest peticion, String servicio) throws MensajeFallido {
        try {
            return httpClient.send(peticion, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new MensajeFallido("No se pudo conectar con " + servicio + ": " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MensajeFallido("La llamada a " + servicio + " fue interrumpida");
        }
    }

    /** El 422 de ms-talleres por poliza no vigente trae ese motivo en el campo "mensaje" del error. */
    private static boolean esRechazoPorPoliza(String cuerpo) {
        String mensaje = mensajeDeError(cuerpo);
        return mensaje != null && mensaje.contains(AsignacionServiceImpl.MOTIVO_SIN_POLIZA_VIGENTE);
    }

    private static String mensajeDeError(String cuerpo) {
        try {
            JsonNode nodo = JSON.readTree(cuerpo);
            JsonNode mensaje = nodo != null ? nodo.get("mensaje") : null;
            return mensaje != null && mensaje.isString() ? mensaje.asString() : cuerpo;
        } catch (RuntimeException e) {
            return cuerpo;
        }
    }

    private static void agregarApiKey(HttpRequest.Builder peticion, String key) {
        if (key != null && !key.isBlank()) {
            peticion.header("x-api-key", key);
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
