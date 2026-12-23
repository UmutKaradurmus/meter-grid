package dev.karadurmus.metergrid;

/** The images compose.yaml pins; {@code ImagePinTest} keeps the two in step. */
final class Images {

    static final String POSTGRES = "postgres:18@sha256:5bf055c7e002b432aea71501b03b09c53097f68e4456a87529efb48637fae579";
    static final String MOSQUITTO =
            "eclipse-mosquitto:2@sha256:fa12172a051310efe5bcb7a6a11b77bd5faacb82cbacd7742aa758bf024fd8e4";

    private Images() {
    }
}
