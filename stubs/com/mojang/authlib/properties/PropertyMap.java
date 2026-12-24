package com.mojang.authlib.properties;
public class PropertyMap extends com.google.common.collect.ForwardingMultimap<String, Property> {
    public static final PropertyMap EMPTY = null;
    public PropertyMap(com.google.common.collect.Multimap<String, Property> m) {}
    protected com.google.common.collect.Multimap<String, Property> delegate() { return null; }
}
