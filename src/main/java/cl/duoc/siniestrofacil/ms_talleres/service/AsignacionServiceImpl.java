
package cl.duoc.siniestrofacil.ms_talleres.service;

import cl.duoc.siniestrofacil.ms_talleres.cliente.PolizasClient;
import cl.duoc.siniestrofacil.ms_talleres.cliente.VigenciaPoliza;
import cl.duoc.siniestrofacil.ms_talleres.dto.AsignacionRequest;
import cl.duoc.siniestrofacil.ms_talleres.dto.AsignacionResponse;
import cl.duoc.siniestrofacil.ms_talleres.model.Asignacion;
import cl.duoc.siniestrofacil.ms_talleres.model.EstadoAsignacion;
import cl.duoc.siniestrofacil.ms_talleres.model.Taller;
import cl.duoc.siniestrofacil.ms_talleres.repository.AsignacionRepository;
import cl.duoc.siniestrofacil.ms_talleres.repository.TallerRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;

@Service
@Transactional(readOnly = true)
public class AsignacionServiceImpl implements AsignacionService {

    /**
     * Texto que identifica el rechazo por poliza no vigente dentro del mensaje del 422.
     * La Lambda asignarTaller lo usa para distinguir este resultado de negocio (denuncia RECHAZADA)
     * de un 422 por falta de cupo (que si se reintenta).
     */
    public static final String MOTIVO_SIN_POLIZA_VIGENTE = "no tiene póliza vigente";

    private final AsignacionRepository asignacionRepository;
    private final TallerRepository tallerRepository;
    private final TallerMapper tallerMapper;
    private final PolizasClient polizasClient;

    public AsignacionServiceImpl(AsignacionRepository asignacionRepository,
                                 TallerRepository tallerRepository,
                                 TallerMapper tallerMapper,
                                 PolizasClient polizasClient) {
        this.asignacionRepository = asignacionRepository;
        this.tallerRepository = tallerRepository;
        this.tallerMapper = tallerMapper;
        this.polizasClient = polizasClient;
    }

    @Override
    @Transactional
    public AsignacionResponse asignar(AsignacionRequest request) {
        String folio = request.folioDenuncia().toUpperCase();
        if (asignacionRepository.existsByFolioDenunciaAndEstadoNot(folio, EstadoAsignacion.CANCELADA)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "La denuncia " + folio + " ya tiene un taller asignado");
        }
        String patente = request.patenteVehiculo().toUpperCase();
        validarPolizaVigente(patente);

        Taller taller = request.tallerId() != null
                ? validarTallerElegido(request.tallerId())
                : elegirTallerDisponible(request.comunaPreferida());

        Asignacion asignacion = new Asignacion(
                folio,
                patente,
                request.descripcionDanos(),
                LocalDateTime.now(),
                EstadoAsignacion.ASIGNADA,
                taller);
        Asignacion guardada;
        try {
            // saveAndFlush fuerza el INSERT aqui, para traducir la violacion de la restriccion UNIQUE (folio_activo)
            guardada = asignacionRepository.saveAndFlush(asignacion);
        } catch (DataIntegrityViolationException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "La denuncia " + folio + " ya tiene un taller asignado");
        }
        taller.getAsignaciones().add(guardada);
        return tallerMapper.toResponse(guardada);
    }

    @Override
    public List<AsignacionResponse> listar(EstadoAsignacion estado, String folioDenuncia) {
        List<Asignacion> asignaciones;
        if (folioDenuncia != null && !folioDenuncia.isBlank()) {
            asignaciones = asignacionRepository.findByFolioDenuncia(folioDenuncia.toUpperCase());
        } else if (estado != null) {
            asignaciones = asignacionRepository.findByEstado(estado);
        } else {
            asignaciones = asignacionRepository.findAll();
        }
        return asignaciones.stream()
                .filter(a -> estado == null || a.getEstado() == estado)
                .map(tallerMapper::toResponse)
                .toList();
    }

    @Override
    public AsignacionResponse obtenerPorId(Long id) {
        return tallerMapper.toResponse(buscar(id));
    }

    @Override
    @Transactional
    public AsignacionResponse confirmarRecepcion(Long id, String observaciones) {
        Asignacion asignacion = buscar(id);
        if (asignacion.getEstado() != EstadoAsignacion.ASIGNADA) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT,
                    "Solo se puede confirmar la recepción de una asignación en estado ASIGNADA (estado actual: "
                            + asignacion.getEstado() + ")");
        }
        asignacion.setEstado(EstadoAsignacion.VEHICULO_RECIBIDO);
        asignacion.setFechaRecepcion(LocalDateTime.now());
        asignacion.setObservacionesRecepcion(observaciones);
        return tallerMapper.toResponse(asignacionRepository.save(asignacion));
    }

    @Override
    @Transactional
    public AsignacionResponse cambiarEstado(Long id, EstadoAsignacion nuevoEstado) {
        Asignacion asignacion = buscar(id);
        if (nuevoEstado == EstadoAsignacion.VEHICULO_RECIBIDO) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "Para registrar la recepción use PATCH /api/v2/asignaciones/{id}/recepcion");
        }
        if (!asignacion.getEstado().puedeCambiarA(nuevoEstado)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT,
                    "Transición de estado no permitida: " + asignacion.getEstado() + " -> " + nuevoEstado);
        }
        asignacion.setEstado(nuevoEstado);
        return tallerMapper.toResponse(asignacionRepository.save(asignacion));
    }

    @Override
    @Transactional
    public void eliminar(Long id) {
        Asignacion asignacion = buscar(id);
        asignacion.getTaller().getAsignaciones().remove(asignacion);
        asignacionRepository.delete(asignacion);
    }

    /**
     * Regla de negocio: solo se asigna taller si el vehiculo tiene una poliza vigente en ms-polizas.
     * Sin poliza vigente responde 422 (la denuncia no esta cubierta). Si ms-polizas no responde,
     * PolizasClient lanza 503 y la asignacion no se hace sin verificar.
     */
    private void validarPolizaVigente(String patente) {
        VigenciaPoliza poliza = polizasClient.consultarVigencia(patente);
        if (!poliza.vigente()) {
            String motivo = poliza.motivo() != null ? poliza.motivo() : "sin detalle de ms-polizas";
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT,
                    "El vehículo " + patente + " " + MOTIVO_SIN_POLIZA_VIGENTE + ": " + motivo);
        }
    }

    private Taller elegirTallerDisponible(String comunaPreferida) {
        Comparator<Taller> porComuna = Comparator.comparing(
                t -> comunaPreferida == null || !t.getComuna().equalsIgnoreCase(comunaPreferida));
        return tallerRepository.findByDisponibleTrue().stream()
                .filter(t -> t.puedeRecibirAsignacion())
                .min(porComuna.thenComparing(t -> t.cuposLibres(), Comparator.reverseOrder()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "No hay talleres disponibles para asignar la denuncia"));
    }

    private Taller validarTallerElegido(Long tallerId) {
        Taller taller = tallerRepository.findById(tallerId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Taller no encontrado con id " + tallerId));
        if (!taller.puedeRecibirAsignacion()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "El taller " + taller.getNombre() + " no está disponible o no tiene cupos");
        }
        return taller;
    }

    private Asignacion buscar(Long id) {
        return asignacionRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Asignación no encontrada con id " + id));
    }
}
