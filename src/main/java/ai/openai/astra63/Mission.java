package ai.openai.astra63;

import se.hirt.searobots.api.Vec3;

/** The entire handoff between the sonar room and one weapon. */
record Mission(Vec3 position, Vec3 velocity, boolean anticipateTurn) {
    Mission(Vec3 position, Vec3 velocity) {
        this(position, velocity, false);
    }

    String encode() {
        return position.x() + "," + position.y() + "," + position.z() + ","
                + velocity.x() + "," + velocity.y() + "," + velocity.z() + (anticipateTurn ? ",1" : "");
    }

    static Mission decode(String data) {
        var parts = data.split(",");
        return new Mission(vector(parts, 0), vector(parts, 3), parts.length > 6 && parts[6].equals("1"));
    }

    private static Vec3 vector(String[] parts, int i) {
        return new Vec3(Double.parseDouble(parts[i]), Double.parseDouble(parts[i + 1]), Double.parseDouble(parts[i + 2]));
    }
}
