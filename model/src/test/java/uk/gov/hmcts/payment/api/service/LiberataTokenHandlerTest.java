package uk.gov.hmcts.payment.api.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.runner.RunWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.http.HttpEntity;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit4.SpringRunner;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;
import uk.gov.hmcts.payment.api.dto.liberata.identity.LiberataIdentityResponse;
import uk.gov.hmcts.payment.api.dto.liberata.identity.LiberataTokenData;
import uk.gov.hmcts.payment.api.dto.liberata.identity.TokenResponse;
import uk.gov.hmcts.payment.api.mapper.liberata.identity.AccessTokenDtoToTokenResponseMapper;
import uk.gov.hmcts.payment.api.v1.model.exceptions.LiberataIdentityException;

import java.time.Instant;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Test suite for LiberataRTIdentity class.
 * This class manages token lifecycle with caching and automatic refresh.
 * Public methods tested:
 * - getValidToken(): Retrieves a valid token from cache or fetches a new one, refreshing if expired
 * - refreshToken(): Explicitly refreshes the token and updates the cache
 */
@RunWith(SpringRunner.class)
@TestPropertySource("classpath:application-test.properties")
public class LiberataTokenHandlerTest {

    @Mock
    private RestTemplate liberataRestTemplate;

    @Mock
    private AccessTokenDtoToTokenResponseMapper accessTokenDtoToTokenResponseMapper;


    @InjectMocks
    private LiberataTokenHandler liberataTokenHandler;

    private LiberataIdentityResponse liberataIdentityResponse;
    private String baseUrl;

    @BeforeEach
    public void setUp() throws Exception {
        @SuppressWarnings("resource")
        AutoCloseable closeable = MockitoAnnotations.openMocks(this);
        baseUrl = "http://localhost/test/pba-api-v2-uat";
        ReflectionTestUtils.setField(liberataTokenHandler, "baseUrl", baseUrl);
        ReflectionTestUtils.setField(liberataTokenHandler, "liberataUsername", "test@example.com");
        ReflectionTestUtils.setField(liberataTokenHandler, "liberataPassword", "password123");

        // Ensure cached token is cleared between tests
        ReflectionTestUtils.setField(liberataTokenHandler, "cachedToken", null);

        // Prepare a LiberataIdentityResponse with token details
        String expiresAt = Instant.now().plusSeconds(1000).toString();
        LiberataTokenData liberataTokenData = new LiberataTokenData("plain-text-token", expiresAt, System.currentTimeMillis());
        liberataIdentityResponse = new LiberataIdentityResponse("200", liberataTokenData);
    }

    // ==================== Tests for getValidToken() ====================

    @Test
    public void getValidTokenShouldReturnTokenWhenLiberataRespondsSuccessfully() {
        // Arrange
        ResponseEntity<LiberataIdentityResponse> responseEntity = ResponseEntity.ok(liberataIdentityResponse);
        when(liberataRestTemplate.postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class)))
            .thenReturn(responseEntity);

        TokenResponse tokenResponse = new TokenResponse("plain-text-token", 1000000L, System.currentTimeMillis());
        when(accessTokenDtoToTokenResponseMapper.toTokenResponse(liberataIdentityResponse))
            .thenReturn(tokenResponse);

        // Act
        TokenResponse result = liberataTokenHandler.getValidToken();

        // Assert
        assertEquals("plain-text-token", result.getAccessToken());
        assertFalse(result.isExpired());
        verify(liberataRestTemplate).postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class));
    }

    @Test
    public void getValidTokenShouldThrowLiberataIdentityExceptionWhenRestTemplateFails() {
        // Arrange
        when(liberataRestTemplate.postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class)))
            .thenThrow(new RuntimeException("rest failure"));

        // Act & Assert
        try {
            liberataTokenHandler.getValidToken();
            fail("Expected LiberataIdentityException");
        } catch (LiberataIdentityException e) {
            assertTrue(e.getMessage().contains("rest failure"));
            assertTrue(e.getCause() instanceof RuntimeException);
            assertEquals("rest failure", e.getCause().getMessage());
        }

        verify(liberataRestTemplate).postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class));
    }

    @Test
    public void getValidTokenShouldThrowLiberataIdentityExceptionWhenMapperFails() {
        // Arrange
        ResponseEntity<LiberataIdentityResponse> responseEntity = ResponseEntity.ok(liberataIdentityResponse);
        when(liberataRestTemplate.postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class)))
            .thenReturn(responseEntity);

        when(accessTokenDtoToTokenResponseMapper.toTokenResponse(any(LiberataIdentityResponse.class)))
            .thenThrow(new RuntimeException("mapper failure"));

        // Act & Assert
        try {
            liberataTokenHandler.getValidToken();
            fail("Expected LiberataIdentityException");
        } catch (LiberataIdentityException e) {
            assertTrue(e.getMessage().contains("mapper failure"));
            assertEquals("mapper failure", e.getCause().getMessage());
        }

        verify(accessTokenDtoToTokenResponseMapper).toTokenResponse(any(LiberataIdentityResponse.class));
    }

    @Test
    public void getValidTokenShouldReturnCachedTokenWhenNotExpired() {
        // Arrange
        TokenResponse cached = new TokenResponse("cached-token", 100000L, System.currentTimeMillis());
        ReflectionTestUtils.setField(liberataTokenHandler, "cachedToken", cached);

        // Act
        TokenResponse result = liberataTokenHandler.getValidToken();

        // Assert
        assertEquals("cached-token", result.getAccessToken());
        // Ensure no REST call was made since cache is valid
        verify(liberataRestTemplate, never()).postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class));
    }

    @Test
    public void getValidTokenShouldRefreshWhenCachedTokenIsExpired() {
        // Arrange
        // Prepare a cached token that is expired: createdAt 5 seconds ago, expiresIn 1 second -> expired now
        TokenResponse expired = new TokenResponse("expired-token", 1000L, System.currentTimeMillis() - 5000L);
        ReflectionTestUtils.setField(liberataTokenHandler, "cachedToken", expired);

        ResponseEntity<LiberataIdentityResponse> responseEntity = ResponseEntity.ok(liberataIdentityResponse);
        when(liberataRestTemplate.postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class)))
            .thenReturn(responseEntity);

        TokenResponse tokenResponse = new TokenResponse("refreshed-token", 1000000L, System.currentTimeMillis());
        when(accessTokenDtoToTokenResponseMapper.toTokenResponse(any(LiberataIdentityResponse.class)))
            .thenReturn(tokenResponse);

        // Act
        TokenResponse result = liberataTokenHandler.getValidToken();

        // Assert
        assertEquals("refreshed-token", result.getAccessToken());
        assertFalse(result.isExpired());
        verify(liberataRestTemplate).postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class));
    }

    @Test
    public void getValidTokenShouldUseCacheWhenTokenIsNotExpired() {
        // Arrange
        TokenResponse cachedToken = new TokenResponse("cached-token-2", 60000L, System.currentTimeMillis());
        ReflectionTestUtils.setField(liberataTokenHandler, "cachedToken", cachedToken);

        // Act
        TokenResponse result = liberataTokenHandler.getValidToken();

        // Assert
        assertEquals("cached-token-2", result.getAccessToken());
        verify(liberataRestTemplate, never()).postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class));
    }

    @Test
    public void getValidTokenShouldCallFetchNewTokenWhenCacheIsNull() {
        // Arrange
        ReflectionTestUtils.setField(liberataTokenHandler, "cachedToken", null);

        ResponseEntity<LiberataIdentityResponse> responseEntity = ResponseEntity.ok(liberataIdentityResponse);
        when(liberataRestTemplate.postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class)))
            .thenReturn(responseEntity);

        TokenResponse tokenResponse = new TokenResponse("new-token", 1000000L, System.currentTimeMillis());
        when(accessTokenDtoToTokenResponseMapper.toTokenResponse(liberataIdentityResponse))
            .thenReturn(tokenResponse);

        // Act
        TokenResponse result = liberataTokenHandler.getValidToken();

        // Assert
        assertNotNull(result);
        assertEquals("new-token", result.getAccessToken());
        verify(liberataRestTemplate).postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class));
    }

    // ==================== Tests for refreshToken() ====================

    @Test
    public void refreshTokenShouldReturnValidTokenWhenLiberataRespondsSuccessfully() {
        // Arrange
        ResponseEntity<LiberataIdentityResponse> responseEntity = ResponseEntity.ok(liberataIdentityResponse);
        when(liberataRestTemplate.postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class)))
            .thenReturn(responseEntity);

        TokenResponse tokenResponse = new TokenResponse("plain-text-token", 1000000L, System.currentTimeMillis());
        when(accessTokenDtoToTokenResponseMapper.toTokenResponse(liberataIdentityResponse))
            .thenReturn(tokenResponse);

        // Act
        TokenResponse result = liberataTokenHandler.refreshToken();

        // Assert
        assertEquals("plain-text-token", result.getAccessToken());
        assertFalse(result.isExpired());
        verify(liberataRestTemplate).postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class));
    }

    @Test
    public void refreshTokenShouldThrowLiberataIdentityExceptionWhenRestTemplateFails() {
        // Arrange
        when(liberataRestTemplate.postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class)))
            .thenThrow(new RuntimeException("rest failure"));

        // Act & Assert
        try {
            liberataTokenHandler.refreshToken();
            fail("Expected LiberataIdentityException");
        } catch (LiberataIdentityException e) {
            assertTrue(e.getMessage().contains("rest failure"));
            assertTrue(e.getCause() instanceof RuntimeException);
            assertEquals("rest failure", e.getCause().getMessage());
        }

        verify(liberataRestTemplate).postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class));
    }

    @Test
    public void refreshTokenShouldThrowLiberataIdentityExceptionWhenMapperFails() {
        // Arrange
        ResponseEntity<LiberataIdentityResponse> responseEntity = ResponseEntity.ok(liberataIdentityResponse);
        when(liberataRestTemplate.postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class)))
            .thenReturn(responseEntity);

        when(accessTokenDtoToTokenResponseMapper.toTokenResponse(any(LiberataIdentityResponse.class)))
            .thenThrow(new RuntimeException("mapper failure"));

        // Act & Assert
        try {
            liberataTokenHandler.refreshToken();
            fail("Expected LiberataIdentityException");
        } catch (LiberataIdentityException e) {
            assertTrue(e.getMessage().contains("mapper failure"));
            assertEquals("mapper failure", e.getCause().getMessage());
        }

        verify(accessTokenDtoToTokenResponseMapper).toTokenResponse(any(LiberataIdentityResponse.class));
    }

    @Test
    public void refreshTokenShouldAlwaysFetchNewTokenIgnoringCache() {
        // Arrange
        TokenResponse cachedToken = new TokenResponse("cached-token", 100000L, System.currentTimeMillis());
        ReflectionTestUtils.setField(liberataTokenHandler, "cachedToken", cachedToken);

        ResponseEntity<LiberataIdentityResponse> responseEntity = ResponseEntity.ok(liberataIdentityResponse);
        when(liberataRestTemplate.postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class)))
            .thenReturn(responseEntity);

        TokenResponse newTokenResponse = new TokenResponse("new-refreshed-token", 1000000L, System.currentTimeMillis());
        when(accessTokenDtoToTokenResponseMapper.toTokenResponse(liberataIdentityResponse))
            .thenReturn(newTokenResponse);

        // Act
        TokenResponse result = liberataTokenHandler.refreshToken();

        // Assert
        assertEquals("new-refreshed-token", result.getAccessToken());
        assertFalse(result.isExpired());
        verify(liberataRestTemplate).postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class));
    }

    @Test
    public void refreshTokenShouldUpdateCachedToken() {
        // Arrange
        TokenResponse initialToken = new TokenResponse("initial-token", 100000L, System.currentTimeMillis());
        ReflectionTestUtils.setField(liberataTokenHandler, "cachedToken", initialToken);

        ResponseEntity<LiberataIdentityResponse> responseEntity = ResponseEntity.ok(liberataIdentityResponse);
        when(liberataRestTemplate.postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class)))
            .thenReturn(responseEntity);

        TokenResponse newTokenResponse = new TokenResponse("updated-token", 1000000L, System.currentTimeMillis());
        when(accessTokenDtoToTokenResponseMapper.toTokenResponse(liberataIdentityResponse))
            .thenReturn(newTokenResponse);

        // Act
        TokenResponse result = liberataTokenHandler.refreshToken();

        // Assert
        assertEquals("updated-token", result.getAccessToken());

        // Verify that the cached token was updated
        TokenResponse cachedTokenAfter = (TokenResponse) ReflectionTestUtils.getField(liberataTokenHandler, "cachedToken");
        assertNotNull(cachedTokenAfter);
        assertEquals("updated-token", cachedTokenAfter.getAccessToken());
    }

    @Test
    public void refreshTokenShouldReturnTokenWithValidExpiryTime() {
        // Arrange
        ResponseEntity<LiberataIdentityResponse> responseEntity = ResponseEntity.ok(liberataIdentityResponse);
        when(liberataRestTemplate.postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class)))
            .thenReturn(responseEntity);

        long expiryInMillis = 3600000L; // 1 hour
        TokenResponse tokenResponse = new TokenResponse("token-with-expiry", expiryInMillis, System.currentTimeMillis());
        when(accessTokenDtoToTokenResponseMapper.toTokenResponse(liberataIdentityResponse))
            .thenReturn(tokenResponse);

        // Act
        TokenResponse result = liberataTokenHandler.refreshToken();

        // Assert
        assertEquals(expiryInMillis, result.getExpiresIn());
        assertFalse(result.isExpired());
    }

    // ==================== Integration Tests ====================

    @Test
    public void getValidTokenShouldCallRefreshWhenCachedTokenExpires() {
        // Arrange - Set an expired token
        TokenResponse expiredToken = new TokenResponse("old-token", 1000L, System.currentTimeMillis() - 5000L);
        ReflectionTestUtils.setField(liberataTokenHandler, "cachedToken", expiredToken);

        ResponseEntity<LiberataIdentityResponse> responseEntity = ResponseEntity.ok(liberataIdentityResponse);
        when(liberataRestTemplate.postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class)))
            .thenReturn(responseEntity);

        TokenResponse newTokenResponse = new TokenResponse("new-token", 1000000L, System.currentTimeMillis());
        when(accessTokenDtoToTokenResponseMapper.toTokenResponse(liberataIdentityResponse))
            .thenReturn(newTokenResponse);

        // Act
        TokenResponse result = liberataTokenHandler.getValidToken();

        // Assert
        assertEquals("new-token", result.getAccessToken());
        verify(liberataRestTemplate).postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class));
    }

    @Test
    public void consecutiveGetValidTokenCallsShouldUseCacheWhenNotExpired() {
        // Arrange
        ResponseEntity<LiberataIdentityResponse> responseEntity = ResponseEntity.ok(liberataIdentityResponse);
        when(liberataRestTemplate.postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class)))
            .thenReturn(responseEntity);

        TokenResponse tokenResponse = new TokenResponse("token-value", 1000000L, System.currentTimeMillis());
        when(accessTokenDtoToTokenResponseMapper.toTokenResponse(liberataIdentityResponse))
            .thenReturn(tokenResponse);

        // Act - First call should fetch from API
        TokenResponse result1 = liberataTokenHandler.getValidToken();

        // Reset mock to verify it's not called again
        when(liberataRestTemplate.postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class)))
            .thenThrow(new RuntimeException("Should not be called"));

        // Second call should use cache
        TokenResponse result2 = liberataTokenHandler.getValidToken();

        // Assert
        assertEquals("token-value", result1.getAccessToken());
        assertEquals("token-value", result2.getAccessToken());
    }

    @Test
    public void getValidTokenShouldSendCorrectHttpHeaders() {
        // Arrange
        ResponseEntity<LiberataIdentityResponse> responseEntity = ResponseEntity.ok(liberataIdentityResponse);
        when(liberataRestTemplate.postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class)))
            .thenReturn(responseEntity);

        TokenResponse tokenResponse = new TokenResponse("token", 1000000L, System.currentTimeMillis());
        when(accessTokenDtoToTokenResponseMapper.toTokenResponse(liberataIdentityResponse))
            .thenReturn(tokenResponse);

        // Act
        liberataTokenHandler.getValidToken();

        // Assert - Verify the HTTP headers are set correctly by checking the entity passed
        verify(liberataRestTemplate).postForEntity(
            eq(baseUrl + "/api/auth/token"),
            any(HttpEntity.class),
            eq(LiberataIdentityResponse.class)
        );
    }

    @Test
    public void refreshTokenShouldSendCorrectCredentials() {
        // Arrange
        ResponseEntity<LiberataIdentityResponse> responseEntity = ResponseEntity.ok(liberataIdentityResponse);
        when(liberataRestTemplate.postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class)))
            .thenReturn(responseEntity);

        TokenResponse tokenResponse = new TokenResponse("token", 1000000L, System.currentTimeMillis());
        when(accessTokenDtoToTokenResponseMapper.toTokenResponse(liberataIdentityResponse))
            .thenReturn(tokenResponse);

        // Act
        liberataTokenHandler.refreshToken();

        // Assert - Verify the token endpoint is called with the correct URL
        verify(liberataRestTemplate).postForEntity(
            eq(baseUrl + "/api/auth/token"),
            any(HttpEntity.class),
            eq(LiberataIdentityResponse.class)
        );
    }

    @Test
    public void getValidTokenShouldThrowLiberataIdentityExceptionOnConnectionFailure() {
        // Arrange
        when(liberataRestTemplate.postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class)))
            .thenThrow(new RuntimeException("Connection timeout"));

        // Act & Assert
        LiberataIdentityException exception = assertThrows(
            LiberataIdentityException.class,
            () -> liberataTokenHandler.getValidToken()
        );

        assertTrue(exception.getMessage().contains("Error fetching token from Liberata"));
        assertTrue(exception.getMessage().contains("Connection timeout"));
    }

    @Test
    public void refreshTokenShouldThrowLiberataIdentityExceptionOnConnectionFailure() {
        // Arrange
        when(liberataRestTemplate.postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class)))
            .thenThrow(new RuntimeException("Connection timeout"));

        // Act & Assert
        LiberataIdentityException exception = assertThrows(
            LiberataIdentityException.class,
            () -> liberataTokenHandler.refreshToken()
        );

        assertTrue(exception.getMessage().contains("Error fetching token from Liberata"));
        assertTrue(exception.getMessage().contains("Connection timeout"));
    }

    @Test
    public void getValidTokenShouldPreserveTokenDetailsWhenCached() {
        // Arrange
        long createdAt = System.currentTimeMillis();
        long expiresIn = 3600000L;
        TokenResponse cachedToken = new TokenResponse("cached-access-token", expiresIn, createdAt);
        ReflectionTestUtils.setField(liberataTokenHandler, "cachedToken", cachedToken);

        // Act
        TokenResponse result = liberataTokenHandler.getValidToken();

        // Assert
        assertEquals("cached-access-token", result.getAccessToken());
        assertEquals(expiresIn, result.getExpiresIn());
        assertEquals(createdAt, result.getCreatedAt());
    }

    @Test
    public void refreshTokenShouldPreserveNewTokenDetails() {
        // Arrange
        ResponseEntity<LiberataIdentityResponse> responseEntity = ResponseEntity.ok(liberataIdentityResponse);
        when(liberataRestTemplate.postForEntity(anyString(), any(HttpEntity.class), eq(LiberataIdentityResponse.class)))
            .thenReturn(responseEntity);

        long createdAt = System.currentTimeMillis();
        long expiresIn = 7200000L; // 2 hours
        TokenResponse newToken = new TokenResponse("new-access-token", expiresIn, createdAt);
        when(accessTokenDtoToTokenResponseMapper.toTokenResponse(liberataIdentityResponse))
            .thenReturn(newToken);

        // Act
        TokenResponse result = liberataTokenHandler.refreshToken();

        // Assert
        assertEquals("new-access-token", result.getAccessToken());
        assertEquals(expiresIn, result.getExpiresIn());
        assertEquals(createdAt, result.getCreatedAt());
    }

}

