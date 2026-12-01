package cl.duoc.siniestrofacil.ms_talleres.config;

import cl.duoc.siniestrofacil.ms_talleres.model.Taller;
import cl.duoc.siniestrofacil.ms_talleres.repository.TallerRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Carga talleres de ejemplo cuando la aplicacion corre en AWS Lambda (perfil "aws") y la base esta vacia:
 * la primera vez con Amazon RDS, o en cada contenedor nuevo en modo demo (H2 en memoria).
 * Sin estos datos la funcion asignarTaller no tendria talleres disponibles a los que asignar.
 */
@Component
@Profile("aws")
public class DatosInicialesAws implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(DatosInicialesAws.class);

    private final TallerRepository tallerRepository;

    public DatosInicialesAws(TallerRepository tallerRepository) {
        this.tallerRepository = tallerRepository;
    }

    @Override
    public void run(String... args) {
        if (tallerRepository.count() > 0) {
            return;
        }
        tallerRepository.saveAll(List.of(
                new Taller("Taller Automotriz Los Andes", 76111222, "8", "Av. Vicuña Mackenna 1234",
                        "Santiago", "+56222334455", "contacto@losandes.cl", 5, true),
                new Taller("Servicio Técnico Providencia", 77333444, "7", "Av. Providencia 2020",
                        "Providencia", "+56229876543", "taller@providencia.cl", 3, true),
                new Taller("Desabolladura Maipú", 78555666, "6", "Av. Pajaritos 3300",
                        "Maipu", "+56221112233", "contacto@maipu.cl", 4, true)));
        log.info("Perfil aws: se cargaron {} talleres de ejemplo en H2", tallerRepository.count());
    }
}
