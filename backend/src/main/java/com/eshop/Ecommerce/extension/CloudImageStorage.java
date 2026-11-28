package com.eshop.Ecommerce.extension;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

/** Signed server-side Cloudinary uploads; local storage remains the default. */
@Component
public class CloudImageStorage {
    private final String cloud, key, secret;
    private final ObjectMapper mapper;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public CloudImageStorage(@Value("${nothing.cloudinary.cloud-name:}") String cloud,
            @Value("${nothing.cloudinary.api-key:}") String key,
            @Value("${nothing.cloudinary.api-secret:}") String secret, ObjectMapper mapper) {
        this.cloud=cloud; this.key=key; this.secret=secret; this.mapper=mapper;
        if ((!cloud.isBlank() || !key.isBlank() || !secret.isBlank()) &&
            (!cloud.matches("[a-zA-Z0-9_-]+") || key.isBlank() || secret.isBlank()))
            throw new IllegalArgumentException("Incomplete Cloudinary configuration");
    }
    public boolean enabled() { return !cloud.isBlank(); }

    public String upload(BufferedImage image, String format, String filename) throws IOException {
        try {
            var pixels = new ByteArrayOutputStream();
            if (!ImageIO.write(image, format, pixels)) throw new IOException("Image encoding failed");
            if (pixels.size() > 10 * 1024 * 1024) throw new IOException("Encoded image too large");
            String timestamp = Long.toString(Instant.now().getEpochSecond());
            String signature = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(("timestamp="+timestamp+secret).getBytes(StandardCharsets.UTF_8)));
            String boundary = "Nothing"+UUID.randomUUID();
            var body = new ByteArrayOutputStream();
            field(body,boundary,"api_key",key);
            field(body,boundary,"timestamp",timestamp);
            field(body,boundary,"signature",signature);
            body.write(("--"+boundary+"\r\nContent-Disposition: form-data; name=\"file\"; filename=\""+filename+"\"\r\nContent-Type: image/"+("jpg".equals(format)?"jpeg":format)+"\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            pixels.writeTo(body);
            body.write(("\r\n--"+boundary+"--\r\n").getBytes(StandardCharsets.UTF_8));
            var request = HttpRequest.newBuilder(URI.create("https://api.cloudinary.com/v1_1/"+cloud+"/image/upload"))
                .timeout(Duration.ofSeconds(35)).header("Content-Type","multipart/form-data; boundary="+boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build();
            var response = client.send(request,HttpResponse.BodyHandlers.ofString());
            if(response.statusCode()/100!=2) throw new IOException("Cloud image upload failed");
            String url=mapper.readTree(response.body()).path("secure_url").asText();
            if(!url.startsWith("https://res.cloudinary.com/"+cloud+"/")) throw new IOException("Invalid cloud image URL");
            return url;
        } catch(InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException("Upload interrupted",e); }
          catch(java.security.GeneralSecurityException e) { throw new IOException("Upload signing failed",e); }
    }
    private static void field(ByteArrayOutputStream body,String boundary,String name,String value) throws IOException {
        body.write(("--"+boundary+"\r\nContent-Disposition: form-data; name=\""+name+"\"\r\n\r\n"+value+"\r\n").getBytes(StandardCharsets.UTF_8));
    }
}
