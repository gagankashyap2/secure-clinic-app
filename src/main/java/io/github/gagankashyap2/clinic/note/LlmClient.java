package io.github.gagankashyap2.clinic.note;

/** A language model that answers one system prompt and one user message. */
interface LlmClient {

    /**
     * Returns the model's answer, never blank. Fails with a 502 {@code ResponseStatusException} that carries
     * nothing from the request or the response.
     */
    String complete(String systemPrompt, String userText);
}
