package cl.duoc.siniestrofacil.ms_talleres.lambda;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Mensaje que ms-denuncias publica en la cola SQS cuando se registra una denuncia.
 *
 * <pre>
 * {"tipo":"DENUNCIA_REGISTRADA","folio":"A1B2C3D4","rutAsegurado":"19123456-7",
 *  "patenteVehiculo":"ABCD12","descripcion":"Choque por alcance","fechaRegistro":"2026-11-28T12:00:00"}
 * </pre>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record DenunciaRegistradaEvent(
        String tipo,
        String folio,
        String rutAsegurado,
        String patenteVehiculo,
        String descripcion,
        String comuna,
        String fechaRegistro
) {
}
