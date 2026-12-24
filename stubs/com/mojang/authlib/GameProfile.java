package com.mojang.authlib;
public record GameProfile(java.util.UUID id, String name, com.mojang.authlib.properties.PropertyMap properties) {
    public GameProfile(java.util.UUID id, String name) { this(id, name, com.mojang.authlib.properties.PropertyMap.EMPTY); }
}
