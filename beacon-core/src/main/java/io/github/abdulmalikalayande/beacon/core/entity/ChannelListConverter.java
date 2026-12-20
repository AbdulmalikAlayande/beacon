package io.github.abdulmalikalayande.beacon.core.entity;

import io.github.abdulmalikalayande.beacon.api.enums.NotificationChannel;
import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/** Stores a list of channels as comma-separated names. A null or empty list is stored as NULL. */
@Converter
public class ChannelListConverter implements AttributeConverter<List<NotificationChannel>, String> {

	private static final String SEPARATOR = ",";

	@Override
	public String convertToDatabaseColumn(List<NotificationChannel> channels) {
		if (channels == null || channels.isEmpty()) {
			return null;
		}
		return channels.stream().distinct().map(Enum::name).collect(Collectors.joining(SEPARATOR));
	}

	@Override
	public List<NotificationChannel> convertToEntityAttribute(String names) {
		if (names == null || names.isBlank()) {
			return List.of();
		}
		return Arrays.stream(names.split(SEPARATOR)).map(NotificationChannel::valueOf).toList();
	}
}
