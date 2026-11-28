package cl.duoc.siniestrofacil.ms_talleres.repository;

import cl.duoc.siniestrofacil.ms_talleres.model.Asignacion;
import cl.duoc.siniestrofacil.ms_talleres.model.EstadoAsignacion;
import cl.duoc.siniestrofacil.ms_talleres.model.Taller;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.dao.DataIntegrityViolationException;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Verifica el mapeo JPA y la relación Taller (1) -> (N) Asignacion contra H2. */
@DataJpaTest
class AsignacionRepositoryTest {

    @Autowired
    private TallerRepository tallerRepository;

    @Autowired
    private AsignacionRepository asignacionRepository;

    @Test
    void guardaAsignacionesDeUnTallerYLasConsultaPorLaRelacion() {
        Taller taller = tallerRepository.save(new Taller("Taller Los Andes", 77123450, "K",
                "Av. Vicuña Mackenna 1234", "Santiago", "+56222334455", "contacto@tallerlosandes.cl", 5, true));

        asignacionRepository.save(new Asignacion("A1B2C3D4", "ABCD12", "Choque",
                LocalDateTime.now(), EstadoAsignacion.ASIGNADA, taller));

        assertThat(asignacionRepository.findByTallerId(taller.getId())).hasSize(1);
        assertThat(asignacionRepository.existsByFolioDenunciaAndEstadoNot("A1B2C3D4", EstadoAsignacion.CANCELADA)).isTrue();
        assertThat(tallerRepository.findByDisponibleTrue()).extracting(t -> t.getRut()).contains(77123450);
    }

    @Test
    void noPermiteDosAsignacionesVigentesDelMismoFolio_peroSiReasignarUnaCancelada() {
        Taller taller = tallerRepository.save(new Taller("Taller Los Andes", 77123450, "K",
                "Av. Vicuña Mackenna 1234", "Santiago", "+56222334455", "contacto@tallerlosandes.cl", 5, true));
        asignacionRepository.saveAndFlush(new Asignacion("A1B2C3D4", "ABCD12", "Choque",
                LocalDateTime.now(), EstadoAsignacion.ASIGNADA, taller));

        // Segunda asignacion vigente del mismo folio: la restriccion UNIQUE la rechaza
        assertThatThrownBy(() -> asignacionRepository.saveAndFlush(new Asignacion("A1B2C3D4", "ABCD12", "Choque",
                LocalDateTime.now(), EstadoAsignacion.ASIGNADA, taller)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void unaAsignacionCanceladaLiberaElFolio() {
        Taller taller = tallerRepository.save(new Taller("Taller Los Andes", 77123450, "K",
                "Av. Vicuña Mackenna 1234", "Santiago", "+56222334455", "contacto@tallerlosandes.cl", 5, true));
        Asignacion cancelada = new Asignacion("A1B2C3D4", "ABCD12", "Choque",
                LocalDateTime.now(), EstadoAsignacion.ASIGNADA, taller);
        cancelada.setEstado(EstadoAsignacion.CANCELADA);
        asignacionRepository.saveAndFlush(cancelada);

        asignacionRepository.saveAndFlush(new Asignacion("A1B2C3D4", "ABCD12", "Choque",
                LocalDateTime.now(), EstadoAsignacion.ASIGNADA, taller));

        assertThat(asignacionRepository.findByFolioDenuncia("A1B2C3D4")).hasSize(2);
    }
}
