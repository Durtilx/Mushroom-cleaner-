package com.example.mushroomaddon;

import meteordevelopment.meteorclient.addons.MeteorAddon;
import meteordevelopment.meteorclient.systems.modules.Modules;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class MushroomAddon extends MeteorAddon {
    public static final Logger LOG = LoggerFactory.getLogger("Mushroom Clearer");

    @Override
    public void onInitialize() {
        LOG.info("Initializing Mushroom Clearer");
        Modules.get().add(new MushroomClearer());
    }

    @Override
    public String getPackage() {
        return "com.example.mushroomaddon";
    }
}
