package uk.gov.hmcts.payment.api.service;

import lombok.val;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.CachePut;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestTemplate;
import uk.gov.hmcts.payment.api.dto.liberata.identity.LiberataIdentityResponse;
import uk.gov.hmcts.payment.api.dto.liberata.identity.TokenResponse;
import uk.gov.hmcts.payment.api.mapper.liberata.account.LiberataAccountMapper;
import uk.gov.hmcts.payment.api.mapper.liberata.identity.AccessTokenDtoToTokenResponseMapper;
import uk.gov.hmcts.payment.api.v1.model.exceptions.LiberataIdentityException;

@Service
public class LiberataTokenHandler {

    private TokenResponse cachedToken;
    private static final Logger LOG = LoggerFactory.getLogger(LiberataRealTimeAPI.class);

    @Autowired()
    @Qualifier("liberataRestTemplate")
    private RestTemplate liberataRestTemplate;

    @Autowired()
    private AccessTokenDtoToTokenResponseMapper accessTokenDtoToTokenResponseMapper;

    @Autowired
    private LiberataAccountMapper liberataAccountMapper;

    @Value("${liberata.api.realtime.account.url}")
    private String baseUrl;

    @Value("${liberata.api.realtime.account.username}")
    private String liberataUsername;

    @Value("${liberata.api.realtime.account.password}")
    private String liberataPassword;

    private TokenResponse getToken() {
        if (cachedToken != null && !cachedToken.isExpired()) {
            LOG.warn("Using cached token. Token expires at: {}", cachedToken.getExpiresIn());
            return cachedToken;
        }
        LOG.warn("Cached token is null or expired. Fetching new token from Liberata.");
        cachedToken = fetchNewToken();
        return cachedToken;
    }

    @Cacheable(value = "liberataToken", sync = true)
    public TokenResponse getValidToken() {
        LOG.warn("Invoking getValidToken. Checking if cached token is valid or needs refresh.");
        val token = getToken();
        return token.isExpired() ? refreshToken() : token;
    }

    @CachePut(value = "liberataToken")
    public TokenResponse refreshToken() {
        cachedToken = fetchNewToken();
        LOG.warn("The token has been refreshed. New token expires at: {}", cachedToken.getExpiresIn());
        return cachedToken;
    }

    private TokenResponse fetchNewToken() {
        val headers = new HttpHeaders();
        val formData = new LinkedMultiValueMap<String, String>();

        headers.setAccept(java.util.Collections.singletonList(MediaType.APPLICATION_JSON));
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
        formData.add("email", liberataUsername);
        formData.add("password", liberataPassword);
        val request = new HttpEntity<MultiValueMap<String, String>>(formData, headers);

        try {
            val response = liberataRestTemplate.postForEntity(baseUrl + "/api/auth/token", request, LiberataIdentityResponse.class);
            return accessTokenDtoToTokenResponseMapper.toTokenResponse(response.getBody());
        } catch (Exception exception) {
            LOG.error("Error fetching token from Liberata: {}", exception.getMessage(), exception);
            throw new LiberataIdentityException("Error fetching token from Liberata: " + exception.getMessage(), exception);
        }
    }


}
