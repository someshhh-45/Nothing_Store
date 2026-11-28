package com.eshop.Ecommerce.extension;

import com.eshop.Ecommerce.Model.Category;
import com.eshop.Ecommerce.Model.Product;
import com.eshop.Ecommerce.Repositories.CategoryRepo;
import com.eshop.Ecommerce.Repositories.ProductRepo;
import com.eshop.Ecommerce.Util.AuthUtil;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.*;
import java.util.Locale;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Seller-owned product creation and image upload; reuses products, categories and catalog events. */
@RestController
@RequestMapping("/api/seller/listings")
public class SellerListingController {
    private final ProductRepo products;
    private final CategoryRepo categories;
    private final AuthUtil auth;
    private final DomainEvents events;
    private final Path uploadDirectory;
    private final CloudImageStorage cloudImages;

    public SellerListingController(ProductRepo products, CategoryRepo categories, AuthUtil auth,
                                   DomainEvents events,
                                   @Value("${nothing.upload.dir:/app/product-uploads}") String uploadDirectory, CloudImageStorage cloudImages) {
        this.products=products;this.categories=categories;this.auth=auth;this.events=events;
        this.uploadDirectory=Path.of(uploadDirectory);
        this.cloudImages=cloudImages;
    }

    public record CreateListing(
        @NotNull Long categoryId,
        @NotBlank @Size(min=3,max=150) String productName,
        @NotBlank @Size(min=10,max=255) String description,
        @NotBlank @Size(max=90) String brand,
        @NotBlank @Size(max=120) String city,
        @NotNull @DecimalMin("0.01") @DecimalMax("10000000.00") Double price,
        @NotNull @Min(0) @Max(1000000) Integer quantity
    ) {}

    @GetMapping
    @Transactional(readOnly=true)
    public java.util.List<java.util.Map<String,Object>> mine(){
        var page=products.findByUser(auth.loggedInUser(),org.springframework.data.domain.PageRequest.of(0,100));
        return page.getContent().stream().map(p->{
            java.util.Map<String,Object> result=new java.util.LinkedHashMap<>();
            result.put("productId",p.getProductId());
            result.put("productName",p.getProductName());
            result.put("description",p.getDescription());result.put("brand",p.getBrand());
            result.put("city",p.getCity());result.put("price",p.getPrice());
            result.put("quantity",p.getQuantity());result.put("image",p.getImage());
            result.put("discount",p.getDiscount());result.put("specialPrice",p.getSpecialPrice());
            result.put("categoryId",p.getCategory()==null?null:p.getCategory().getCategoryId());
            result.put("status",p.getListingStatus());result.put("reviewNote",p.getListingReviewNote());
            result.put("catalogProductId",p.getCatalogProductId());
            return result;
        }).toList();
    }

    public record MatchListing(@NotNull Long catalogProductId,
        @NotBlank @Size(max=120) String city,
        @NotNull @DecimalMin("0.01") @DecimalMax("10000000.00") Double price,
        @NotNull @Min(0) @Max(1000000) Integer quantity) {}

    @PostMapping("/match")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public Map<String,Object> matchExisting(@Valid @RequestBody MatchListing input){
        if(!Double.isFinite(input.price()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Price must be finite");
        Product canonical=products.findById(input.catalogProductId())
            .orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND,"Catalog product not found"));
        if(canonical.getCatalogProductId()!=null || canonical.getVariantGroup()!=null || canonical.getSizeType()!=null ||
           !"APPROVED".equals(canonical.getListingStatus()) || canonical.getQuantity()==null ||
           canonical.getCategory()==null || "Coffee".equalsIgnoreCase(canonical.getCategory().getCategoryName()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Only approved products without size variants can be matched");
        Long sellerId=auth.loggedInUserId();
        if((canonical.getUser()!=null && sellerId.equals(canonical.getUser().getUserid())) ||
            products.existsByUser_UseridAndCatalogProductId(sellerId,canonical.getProductId()))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"You already sell this catalog item");
        Product listing=new Product();
        listing.setCatalogProductId(canonical.getProductId());
        listing.setUser(auth.loggedInUser());listing.setCategory(canonical.getCategory());
        listing.setProductName(canonical.getProductName());listing.setDescription(canonical.getDescription());
        listing.setBrand(canonical.getBrand());listing.setImage(canonical.getImage());
        listing.setCity(input.city().trim());listing.setPrice(input.price());listing.setSpecialPrice(input.price());
        listing.setQuantity(input.quantity());listing.setDiscount(0);listing.setListingStatus("PENDING");
        Product saved=products.save(listing);
        events.record("PRODUCT_CHANGED",saved.getProductId(),null);
        return Map.of("productId",saved.getProductId(),"catalogProductId",canonical.getProductId(),
            "status","PENDING","message","Seller offer submitted for approval");
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public Map<String,Object> create(@Valid @RequestBody CreateListing input) {
        if(!Double.isFinite(input.price()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Price must be finite");
        Category category=categories.findById(input.categoryId())
            .orElseThrow(()->new ResponseStatusException(HttpStatus.BAD_REQUEST,"Choose a valid category"));
        if("Coffee".equalsIgnoreCase(category.getCategoryName()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Choose a marketplace category");
        Product p=new Product();
        p.setCategory(category);
        p.setUser(auth.loggedInUser());
        p.setProductName(input.productName().trim());
        p.setDescription(input.description().trim());
        p.setBrand(input.brand().trim());
        p.setCity(input.city().trim());
        p.setPrice(input.price());
        p.setSpecialPrice(input.price());
        p.setQuantity(input.quantity());
        p.setDiscount(0);
        p.setListingStatus("PENDING");
        Product saved=products.save(p);
        events.record("PRODUCT_CHANGED",saved.getProductId(),null);
        return Map.of("productId",saved.getProductId(),"status","PENDING",
            "message","Product submitted for administrator review");
    }

    @PutMapping("/{productId}")
    @Transactional
    public Map<String,Object> update(@PathVariable Long productId,@Valid @RequestBody CreateListing input){
        Product p=products.findByIdForInventoryUpdate(productId)
            .orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND,"Product not found"));
        if(p.getUser()==null||!p.getUser().getUserid().equals(auth.loggedInUserId()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"You may only edit your own products");
        if(!Double.isFinite(input.price()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Price must be finite");
        Category category=categories.findById(input.categoryId())
            .orElseThrow(()->new ResponseStatusException(HttpStatus.BAD_REQUEST,"Choose a valid category"));
        if("Coffee".equalsIgnoreCase(category.getCategoryName()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Choose a marketplace category");
        if(p.getCatalogProductId()!=null){
            Product canonical=products.findById(p.getCatalogProductId())
                .orElseThrow(()->new ResponseStatusException(HttpStatus.CONFLICT,"Original catalog item no longer exists"));
            if(!"APPROVED".equals(canonical.getListingStatus()))
                throw new ResponseStatusException(HttpStatus.CONFLICT,"Catalog item is not available");
            if(!category.getCategoryId().equals(canonical.getCategory().getCategoryId()) ||
               !input.productName().trim().equals(canonical.getProductName()) ||
               !input.description().trim().equals(canonical.getDescription()) ||
               !input.brand().trim().equals(canonical.getBrand()))
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Matched product identity cannot be changed; edit price, stock or dispatch city");
        }
        p.setCategory(category);
        p.setProductName(input.productName().trim());p.setDescription(input.description().trim());
        p.setBrand(input.brand().trim());p.setCity(input.city().trim());
        p.setPrice(input.price());p.setSpecialPrice(input.price());
        p.setQuantity(input.quantity());p.setDiscount(0);
        p.setListingStatus("PENDING");p.setListingReviewNote(null);
        products.save(p);
        events.record("PRODUCT_CHANGED",p.getProductId(),null);
        return Map.of("productId",p.getProductId(),"status","PENDING");
    }

    @PostMapping(path="/{productId}/image",consumes="multipart/form-data")
    @Transactional
    public Map<String,Object> uploadImage(@PathVariable Long productId,@RequestParam("image") MultipartFile upload) {
        Product p=products.findById(productId)
            .orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND,"Product not found"));
        if(p.getUser()==null || !p.getUser().getUserid().equals(auth.loggedInUserId()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"You may only upload images for your products");
        if(upload.isEmpty()||upload.getSize()>3*1024*1024)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Upload a PNG or JPEG image smaller than 3 MB");
        String type=upload.getContentType();
        if(!"image/png".equals(type)&&!"image/jpeg".equals(type))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Only PNG and JPEG images are supported");
        final BufferedImage image;
        try {
            byte[] bytes=upload.getBytes();
            try(var stream=new ByteArrayInputStream(bytes)){
                image=ImageIO.read(stream);
            }
        } catch(IOException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Image cannot be read");
        }
        if(image==null||image.getWidth()<1||image.getHeight()<1||
           image.getWidth()>4000||image.getHeight()>4000||
           (long)image.getWidth()*image.getHeight()>16_000_000L)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Image is invalid or dimensions exceed 4000 pixels");
        // Re-encode pixels instead of storing untrusted file bytes or filenames.
        String format="image/png".equals(type)?"png":"jpg";
        String filename=UUID.randomUUID().toString().toLowerCase(Locale.ROOT)+"."+format;
        try{
            if(cloudImages.enabled()) {
                p.setImage(cloudImages.upload(image,format,filename));
            } else {
                Files.createDirectories(uploadDirectory);
                Path target=uploadDirectory.resolve(filename);
                if(!ImageIO.write(image,format,target.toFile()))
                    throw new IOException("No image encoder available");
                p.setImage("/uploads/"+filename);
            }
            p.setListingStatus("PENDING");
            p.setListingReviewNote(null);
            products.save(p);
            events.record("PRODUCT_CHANGED",p.getProductId(),null);
            return Map.of("productId",p.getProductId(),"image",p.getImage());
        }catch(IOException ex){
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Image storage is temporarily unavailable");
        }
    }
}
