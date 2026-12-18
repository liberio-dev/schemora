package dev.liberio.schemora.sample;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.GeneratedValue;
import javax.persistence.GenerationType;
import javax.persistence.Id;
import javax.persistence.Table;
import java.math.BigDecimal;

/** A product in the catalog. The table is created by Schemora, not Hibernate. */
@Entity
@Table(name = "products")
public class Product {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "category_id", nullable = false)
    private Long categoryId;

    @Column(name = "sku", nullable = false)
    private String sku;

    @Column(nullable = false)
    private BigDecimal amount;

    @Column(name = "stock_qty", nullable = false)
    private Short stockQty;

    @Column(name = "discount_percent")
    private BigDecimal discountPercent;

    protected Product() {
    }

    public Product(Long categoryId, String sku, BigDecimal amount, int stockQty) {
        this.categoryId = categoryId;
        this.sku = sku;
        this.amount = amount;
        this.stockQty = (short) stockQty;
        this.discountPercent = BigDecimal.ZERO;
    }

    public Long getId() {
        return id;
    }

    public String getSku() {
        return sku;
    }

    public BigDecimal getAmount() {
        return amount;
    }
}
