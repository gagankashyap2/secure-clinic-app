package io.github.gagankashyap2.clinic;

import org.springframework.boot.actuate.autoconfigure.web.server.ManagementPortType;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Stops a start that would serve metrics and health details on the API port, where the rules for the
 * management endpoints would then open them to anyone. That happens when the management port is set equal
 * to the server port, or to nothing.
 */
@Component
class ManagementPortCheck {

    ManagementPortCheck(Environment environment) {
        if (ManagementPortType.get(environment) == ManagementPortType.SAME) {
            throw new IllegalStateException("The management port must differ from the server port");
        }
    }
}