package lombokfix;

import lombok.Data;

@Data
public class Order {
    private final long id;
    private String note;
}
