package cl.duoc.siniestrofacil.ms_talleres.cliente;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Parte de la respuesta de ms-polizas (GET /api/v2/polizas/vigencia) que necesita ms-talleres
 * para decidir si puede asignar un taller. Los demas campos (coberturas, deducible, etc.) se ignoran.
 *
 * @param vigente      true si el vehiculo tiene una poliza que cubre la fecha de hoy
 * @param motivo       explicacion cuando no esta vigente (sin poliza, vencida o suspendida)
 * @param numeroPoliza numero de la poliza encontrada (puede ser null si el vehiculo no tiene ninguna)
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record VigenciaPoliza(boolean vigente, String motivo, String numeroPoliza) {
}
