package io.ledgercore.api;

import java.nio.file.Files;
import java.nio.file.Path;

import io.swagger.v3.parser.OpenAPIV3Parser;
import io.swagger.v3.parser.core.models.ParseOptions;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class OpenApiTest {
	@Test
	void shouldParseThePublishedContractAndResolveItsReferences() throws Exception {
		var options = new ParseOptions();
		options.setResolve(true);
		String source = Files.readString(Path.of("docs/api/openapi.json"));
		var result = new OpenAPIV3Parser().readContents(source, null, options);

		assertThat(result.getMessages()).isEmpty();
		assertThat(result.getOpenAPI().getPaths()).hasSize(14);

		var transfer = result.getOpenAPI().getPaths().get("/api/v1/transfers").getPost();
		assertThat(transfer.getParameters()).anySatisfy(parameter ->
				assertThat(parameter.getName()).isEqualTo("Idempotency-Key"));
		assertThat(transfer.getResponses()).containsKeys("201", "400", "401", "404", "409", "422");
	}
}
