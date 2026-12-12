package com.cc01cc.p.xihe.cp.persistence.entity;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import java.util.UUID;

@Converter
public class UuidStringConverter implements AttributeConverter<String, UUID> {
    @Override
    public UUID convertToDatabaseColumn(String attribute) {
        return attribute == null || attribute.isBlank() ? null : UUID.fromString(attribute);
    }
    @Override
    public String convertToEntityAttribute(UUID dbData) {
        return dbData == null ? null : dbData.toString();
    }
}
