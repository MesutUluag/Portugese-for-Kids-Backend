package com.mesutuluag.portugeseforkidsbackend.story;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;

@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record StoryPage(
		@JsonProperty("pt")
		@JsonPropertyDescription("A1-level European Portuguese sentence a child would say or hear in the current scenario")
		String pt,

		@JsonProperty("en")
		@JsonPropertyDescription("Natural English translation of the Portuguese sentence")
		String en,

		@JsonProperty("tr")
		@JsonPropertyDescription("Natural, idiomatic Turkish translation translated directly from the European Portuguese sentence, preserving every phrase and matching the exact speaker register (informal 'sen' vs polite 'siz')")
		String tr,

		@JsonProperty("mainEmoji")
		@JsonPropertyDescription("One emoji representing the main character or subject of the sentence")
		String mainEmoji,

		@JsonProperty("bgLeft")
		@JsonPropertyDescription("One emoji for the left side background decoration that fits the scene")
		String bgLeft,

		@JsonProperty("bgRight")
		@JsonPropertyDescription("One emoji for the right side background decoration that fits the scene")
		String bgRight,

		@JsonProperty("imagePrompt")
		@JsonPropertyDescription("Image generation prompt for this scene. Must describe a concrete visual: who is doing what, where. Must always end with: colorful cute kids illustration, storybook art, bright colors, simple background, no text. Example for 'Good morning teacher': a smiling child waving at a teacher in a sunny classroom, colorful cute kids illustration, storybook art, bright colors, simple background, no text")
		String imagePrompt
) {
	@JsonCreator
	public StoryPage(
			@JsonProperty("pt") String pt,
			@JsonProperty("en") String en,
			@JsonProperty("tr") String tr,
			@JsonProperty("mainEmoji") String mainEmoji,
			@JsonProperty("bgLeft") String bgLeft,
			@JsonProperty("bgRight") String bgRight,
			@JsonProperty("imagePrompt") String imagePrompt) {
		this.pt = pt;
		this.en = en;
		this.tr = tr;
		this.mainEmoji = mainEmoji;
		this.bgLeft = bgLeft;
		this.bgRight = bgRight;
		this.imagePrompt = imagePrompt;
	}
}
