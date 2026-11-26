package be.vlaanderen.vip.magda.magdamock.client.transformers;

import be.vlaanderen.vip.magda.magdamock.client.logging.LifecyclePhase;
import be.vlaanderen.vip.magda.magdamock.client.logging.RestLogHelper;
import be.vlaanderen.vip.magda.magdamock.config.MissingParameterConfiguration;
import be.vlaanderen.vip.magda.magdamock.config.MockRestMapping;
import be.vlaanderen.vip.magda.magdamock.config.rest.RestParameter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.extension.Parameters;
import com.github.tomakehurst.wiremock.extension.ResponseDefinitionTransformerV2;
import com.github.tomakehurst.wiremock.http.FormParameter;
import com.github.tomakehurst.wiremock.http.QueryParameter;
import com.github.tomakehurst.wiremock.http.Request;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Slf4j
@AllArgsConstructor
public class MagdaRestFileResponseTransformer implements ResponseDefinitionTransformerV2 {
    public static String NAME = "magda-rest-file-response-transformer";
    private final Path filesRoot;

    @Override
    public ResponseDefinition transform(ServeEvent serveEvent) {
        try {
            RestLogHelper.contextSetLifecyclePhase(LifecyclePhase.RESPONSE_ROUTING);
            Request request = serveEvent.getRequest();
            Parameters parameters = serveEvent.getTransformerParameters();

            String id = parameters.getString("mapping-id");

            List<MockRestMapping> mockRestMappingList = MockRestMapping.MAPPINGS.stream().filter(
                    mapping -> mapping.getId().equals(id)
            ).toList();

            log.debug("Fetching all parameters to find a mapping for {}", id);
            List<Path> fileNameOptions = new ArrayList<>();
            List<Path> defaultNameOptions = new ArrayList<>();
            for (MockRestMapping mockRestMapping : mockRestMappingList) {
                List<String> fileParts = getUrlAndQueryParameters(request, mockRestMapping.fileRestParameters());
                List<String> folderParts = getUrlAndQueryParameters(request, mockRestMapping.folderRestParameters());
                if (!mockRestMapping.defaultOnly()) {
                    if (mockRestMapping.missingParameterConfiguration().equals(MissingParameterConfiguration.EmptyString)) {
                        fileNameOptions.addAll(determineFilenameOptions(folderParts, fileParts, mockRestMapping));
                    } else {
                        fileNameOptions.addAll(determineFilenameOptionsWithWildcardBlanks(folderParts, fileParts, mockRestMapping));
                    }
                }
                defaultNameOptions.addAll(determineDefaultOptions(folderParts, fileParts, mockRestMapping));
            }
            if (mockRestMappingList.size() == 1) {
                defaultNameOptions.add(filesRoot.resolve(mockRestMappingList.getFirst().toPath())
                        .resolve("default.json")
                );
            }
            fileNameOptions.addAll(defaultNameOptions);

            boolean stop = false;
            int i = 0;
            Path responseFile = null;
            while (!stop && i < fileNameOptions.size()) {
                Path fileToCheck = fileNameOptions.get(i);
                if (Files.exists(fileToCheck)) {
                    responseFile = fileToCheck;
                    stop = true;
                }
                log.debug("Trying to if file {} exists", fileToCheck);
                i++;
            }

            if (responseFile == null) {
                log.debug("Didn't find any matching file");
                return new ResponseDefinitionBuilder().withStatus(666).build();
            }
            log.debug("Found best matching file: {}", responseFile.toFile().getAbsolutePath());

            JsonNode response = new ObjectMapper().readTree(responseFile.toFile()).get("response");
            ResponseDefinitionBuilder responseDefinitionBuilder = new ResponseDefinitionBuilder();

            int status = response.get("status").asInt();
            responseDefinitionBuilder = responseDefinitionBuilder.withStatus(status);

            if (response.has("body")) {
                String textBody = response.get("body").asText();
                responseDefinitionBuilder = responseDefinitionBuilder.withBody(textBody);
            } else if (response.has("base64Body")) {
                byte[] binaryBody = response.get("base64Body").binaryValue();
                responseDefinitionBuilder = responseDefinitionBuilder.withBody(binaryBody);
            } else if (response.has("jsonBody")) {
                JsonNode body = response.get("jsonBody");
                responseDefinitionBuilder = responseDefinitionBuilder.withJsonBody(body);
            }
            if (response.has("headers")) {
                JsonNode headers = response.get("headers");
                for (Iterator<String> it = headers.fieldNames(); it.hasNext(); ) {
                    String header = it.next();
                    responseDefinitionBuilder.withHeader(header, headers.get(header).asText());
                }
            }
            return responseDefinitionBuilder
                    .withHeader("X-MagdaMock-Content-Location", responseFile.toFile().getAbsolutePath())
                    .build();
        } catch (Exception e) {
            e.printStackTrace();
            log.error("Exception occurred while trying to construct a REST response", e);
            return new ResponseDefinitionBuilder()
                    .withStatus(666)
                    .withHeader("Content-Type", "text/plain; charset=utf-8")
                    .build();
        }
    }

    private List<Path> determineDefaultOptions(List<String> folderPaths, List<String> fileParts, MockRestMapping mockRestMapping) {
        List<Path> fileOptions = new ArrayList<>();
        long count = fileParts.stream().filter(filePart -> filePart != null && !filePart.isEmpty()).count();
        boolean isDefault = mockRestMapping.defaultOnly();
        if (isDefault || count >= 1) {
            fileOptions.add(filesRoot.resolve(mockRestMapping.toPath())
                    .resolve(pathFromStringList(folderPaths))
                    .resolve("default.json")
            );
        }
        List<String> copyFolderPaths = new ArrayList<>(folderPaths);
        while (!copyFolderPaths.isEmpty()) {
            fileOptions.add(filesRoot.resolve(mockRestMapping.toPath())
                    .resolve(pathFromStringList(folderPaths))
                    .resolve("default.json")
            );
            copyFolderPaths.removeLast();
        }
        return fileOptions;
    }

    private List<String> getUrlAndQueryParameters(Request request, List<RestParameter> restParameterList) {
        List<String> fileParts = new ArrayList<>();
        List<RestParameter> keys = new ArrayList<>();

        for (RestParameter restParameter : restParameterList) {
            String key = restParameter.getValue();
            keys.add(restParameter);
            switch (restParameter.getType()) {
                case HEADER -> fileParts.add(request.getHeader(key));
                case QUERY -> {
                    QueryParameter queryParameter = request.queryParameter(key);
                    if (queryParameter.isPresent()) {
                        fileParts.add(queryParameter.firstValue());
                    } else {
                        fileParts.add("");
                    }
                }
                case PATH -> fileParts.add(request.getPathParameters().get(key));
                case BODY -> {
                    FormParameter formParameter = request.formParameter(key);
                    if (formParameter.isPresent()) {
                        fileParts.add(formParameter.firstValue());
                    } else {
                        try {
                            JsonNode j = new ObjectMapper().readTree(request.getBody());
                            if (!key.startsWith("/")) {
                                key = "/" + key;
                            }
                            fileParts.add(j.at(key).asText());
                        } catch (Exception e) {
                            log.error("Error occured while extracting body parameter", e);
                            fileParts.add("");
                        }
                    }
                }
            }
        }

        Map<String, String> restParameters = new HashMap<>();
        for (int i = 0; i < keys.size(); i++) {
            RestParameter key = keys.get(i);
            String value = fileParts.get(i);
            restParameters.put(String.format("%s (%s)", key.getValue(), key.getType()), value);
        }
        MDC.put("MappingKeys", restParameters.toString());
        log.debug("MappingKeys are {}", restParameters);

        return fileParts.stream()
                .map(s -> Optional.ofNullable(s).orElse(""))
                .map(s ->
                        URLEncoder.encode(s, StandardCharsets.UTF_8)
                                .replace("+", "%20")
                )
                .toList();
    }

    private List<Path> determineFilenameOptions(List<String> folderPaths, List<String> fileParts, MockRestMapping mockRestMapping) {
        List<String> fileNames = new ArrayList<>();
        if (!mockRestMapping.defaultOnly()) {
            List<String> filenameParts = new ArrayList<>(fileParts);
            fileNames.add(String.join("&", filenameParts));
            while (!filenameParts.isEmpty()) {
                filenameParts.removeLast();
                fileNames.add(String.join("&", filenameParts));
            }
            fileNames.removeIf(String::isBlank);
        }

        return fileNames.stream().map(
                fileName -> filesRoot
                        .resolve(mockRestMapping.toPath())
                        .resolve(pathFromStringList(folderPaths))
                        .resolve(fileName + ".json")
        ).toList();
    }

    private List<Path> determineFilenameOptionsWithWildcardBlanks(List<String> folderPaths, List<String> fileParts, MockRestMapping mockRestMapping) {
        List<String> fileNames = new ArrayList<>();
        if (!mockRestMapping.defaultOnly()) {
            int i = 1 << fileParts.size();
            while (i-- > 0) {
                List<String> filenameParts = new ArrayList<>();
                for (int j = 0; j < fileParts.size(); j++) {
                    int index = fileParts.size() - j - 1;
                    boolean isSet = (i & (1 << index)) != 0;
                    if (isSet) {
                        filenameParts.add(fileParts.get(j));
                    } else {
                        filenameParts.add("");
                    }
                }
                fileNames.add(String.join("&", filenameParts));

                while (!filenameParts.isEmpty() && filenameParts.getLast().isBlank()) {
                    filenameParts.removeLast();
                    fileNames.add(String.join("&", filenameParts));
                }
            }
        }

        return fileNames.stream().map(
                fileName -> filesRoot
                        .resolve(mockRestMapping.toPath())
                        .resolve(pathFromStringList(folderPaths))
                        .resolve(fileName + ".json")
        ).toList();
    }

    private Path pathFromStringList(List<String> elements) {
        Path returnValue = Path.of("");
        for (String element : elements) {
            returnValue = returnValue.resolve(element);
        }
        return returnValue;
    }

    @Override
    public String getName() {
        return NAME;
    }

    @Override
    public boolean applyGlobally() {
        return false;
    }
}