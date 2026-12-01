package cl.duoc.siniestrofacil.ms_talleres.lambda;

import cl.duoc.siniestrofacil.ms_talleres.MsTalleresApplication;
import com.amazonaws.serverless.exceptions.ContainerInitializationException;
import com.amazonaws.serverless.proxy.model.AwsProxyRequest;
import com.amazonaws.serverless.proxy.model.AwsProxyResponse;
import com.amazonaws.serverless.proxy.spring.SpringBootLambdaContainerHandler;
import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestStreamHandler;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Punto de entrada de la funcion "api" en AWS Lambda.
 * <p>
 * API Gateway (REST API protegida con API key) entrega cada peticion HTTP a este handler,
 * que la reenvia a los controladores de Spring Boot sin necesidad de un servidor Tomcat.
 * El contexto de Spring se crea una sola vez por contenedor (bloque static) y se reutiliza
 * en las invocaciones siguientes.
 */
public class StreamLambdaHandler implements RequestStreamHandler {

    private static final SpringBootLambdaContainerHandler<AwsProxyRequest, AwsProxyResponse> handler;

    static {
        try {
            handler = SpringBootLambdaContainerHandler.getAwsProxyHandler(MsTalleresApplication.class);
        } catch (ContainerInitializationException e) {
            throw new RuntimeException("No se pudo inicializar ms-talleres en AWS Lambda", e);
        }
    }

    @Override
    public void handleRequest(InputStream input, OutputStream output, Context context) throws IOException {
        handler.proxyStream(input, output, context);
    }
}
