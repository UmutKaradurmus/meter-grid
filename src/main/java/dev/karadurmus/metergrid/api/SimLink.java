package dev.karadurmus.metergrid.api;

import java.nio.charset.StandardCharsets;

import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;

import dev.karadurmus.metergrid.config.GridProperties;
import dev.karadurmus.metergrid.reading.SimCounters;
import dev.karadurmus.metergrid.reading.Topics;

/** The line to the simulator: its counters come in, experiment settings go out. */
@Component
@Profile("!sim")
public class SimLink implements SmartLifecycle {

    private final GridProperties grid;
    private volatile Mqtt5AsyncClient client;
    private volatile SimCounters counters;

    public SimLink(GridProperties grid) {
        this.grid = grid;
    }

    public SimCounters counters() {
        return counters;
    }

    public void control(Double speed, Boolean credit, Boolean running) {
        StringBuilder settings = new StringBuilder();
        append(settings, "speed", speed);
        append(settings, "credit", credit);
        append(settings, "running", running);
        client.publishWith().topic(Topics.CONTROL).payload(settings.toString().getBytes(StandardCharsets.US_ASCII))
                .qos(MqttQos.AT_LEAST_ONCE).send().join();
    }

    private static void append(StringBuilder settings, String name, Object value) {
        if (value != null) {
            settings.append(settings.isEmpty() ? "" : ";").append(name).append('=').append(value);
        }
    }

    @Override
    public void start() {
        Mqtt5AsyncClient mqtt = MqttClient.builder().useMqttVersion5().identifier("meter-grid-simlink")
                .serverHost(grid.mqtt().host()).serverPort(grid.mqtt().port())
                .automaticReconnectWithDefaultConfig().buildAsync();
        mqtt.connect().join();
        mqtt.subscribeWith().topicFilter(Topics.SIM_STATS).qos(MqttQos.AT_MOST_ONCE)
                .callback(m -> counters = SimCounters.decode(m.getPayloadAsBytes())).send().join();
        client = mqtt;
    }

    @Override
    public void stop() {
        client.disconnect().exceptionally(e -> null).join();
        client = null;
    }

    @Override
    public boolean isRunning() {
        return client != null;
    }
}
