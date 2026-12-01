package cl.duoc.siniestrofacil.ms_talleres.cliente;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Cliente HTTP de ms-polizas: consulta si un vehiculo tiene poliza vigente antes de asignarle un taller.
 * <p>
 * Configuracion (application.properties / variables de entorno):
 * <ul>
 *   <li>{@code POLIZAS_API_URL}: en Docker Compose / Swarm {@code http://ms-polizas:8084} (red interna);
 *       en AWS, la URL del API Gateway de ms-polizas ({@code https://<id>.execute-api.us-east-1.amazonaws.com/dev}).</li>
 *   <li>{@code POLIZAS_API_KEY}: API key del API Gateway de ms-polizas. Solo se usa en AWS; en Swarm va vacia.</li>
 * </ul>
 * Si ms-polizas no responde o responde un error, se lanza 503 Service Unavailable: la asignacion no se
 * hace "a ciegas". Cuando la peticion viene de la cola SQS, el mensaje se reintenta mas tarde.
 */
@Component
public class PolizasClient {

    static final String RUTA_VIGENCIA = "/api/v2/polizas/vigencia";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final String apiUrl;
    private final String apiKey;
    private final Duration timeout;
    private final HttpClient httpClient;

    @Autowired
    public PolizasClient(@Value("${polizas.api.url}") String apiUrl,
                         @Value("${polizas.api.key:}") String apiKey,
                         @Value("${polizas.api.timeout-segundos:20}") long timeoutSegundos) {
        this(apiUrl, apiKey, Duration.ofSeconds(timeoutSegundos),
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
    }

    /** Constructor para pruebas unitarias. */
    PolizasClient(String apiUrl, String apiKey, Duration timeout, HttpClient httpClient) {
        this.apiUrl = apiUrl;
        this.apiKey = apiKey;
        this.timeout = timeout;
        this.httpClient = httpClient;
    }

    /**
     * Consulta la vigencia de la poliza del vehiculo para la fecha de hoy.
     *
     * @throws ResponseStatusException 503 si ms-polizas no esta configurado, no responde o responde un error
     */
    public VigenciaPoliza consultarVigencia(String patente) {
        if (apiUrl == null || apiUrl.isBlank()) {
            throw noDisponible("la variable POLIZAS_API_URL no esta configurada");
        }
        URI uri = URI.create(quitarBarraFinal(apiUrl) + RUTA_VIGENCIA + "?patente="
                + URLEncoder.encode(patente, StandardCharsets.UTF_8));
        HttpRequest.Builder peticion = HttpRequest.newBuilder(uri)
                .timeout(timeout)
                .header("Accept", "application/json")
                .GET();
        if (apiKey != null && !apiKey.isBlank()) {
            peticion.header("x-api-key", apiKey);
        }

        HttpResponse<String> respuesta;
        try {
            respuesta = httpClient.send(peticion.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            // Algunas excepciones de conexion (ConnectException) no traen mensaje: se informa su tipo
            String causa = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            throw noDisponible("no se pudo conectar con ms-polizas (" + causa + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw noDisponible("la consulta a ms-polizas fue interrumpida");
        }

        if (respuesta.statusCode() != 200) {
            throw noDisponible("ms-polizas respondio HTTP " + respuesta.statusCode());
        }
        try {
            return JSON.readValue(respuesta.body(), VigenciaPoliza.class);
        } catch (RuntimeException e) {
            throw noDisponible("ms-polizas respondio un cuerpo que no se pudo leer");
        }
    }

    private static ResponseStatusException noDisponible(String detalle) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "No se pudo verificar la vigencia de la poliza: " + detalle);
    }

    private static String quitarBarraFinal(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
