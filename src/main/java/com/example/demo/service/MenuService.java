package com.example.demo.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.demo.mapper.MenuMapper;

@Service
public class MenuService {
	private static final Logger log = LoggerFactory.getLogger(MenuService.class);
	private static final AtomicLong RECIPE_ID_SEQUENCE = new AtomicLong(System.currentTimeMillis());

	MenuMapper menuMapper;
	private final StockAvailabilityService availability;
	private final AccountMenuRecipeService recipes;

	public MenuService(MenuMapper menuMapper, StockAvailabilityService availability, AccountMenuRecipeService recipes) {
		this.menuMapper = menuMapper;
		this.availability = availability;
		this.recipes = recipes;
	}

	public List<Map<String, Object>> MenuList(Map<String, Object> paramMap) {
		List<Map<String, Object>> resultList = new ArrayList<>();
		resultList = menuMapper.MenuList(paramMap);
		return resultList;
	}

	public List<Map<String, Object>> DetailList(Map<String, Object> paramMap) {
		List<Map<String, Object>> resultList = new ArrayList<>();
		resultList = menuMapper.DetailList(paramMap);
		return resultList;
	}

	public List<Map<String, Object>> IngredientsList(Map<String, Object> paramMap) {
		List<Map<String, Object>> resultList = new ArrayList<>();
		resultList = menuMapper.IngredientsList(paramMap);
		return resultList;
	}

	// 메뉴 저장
	public int MenuSave(Map<String, Object> paramMap) {
		return menuMapper.MenuSave(paramMap);
	};

	// 식재료 저장
	public int IngredientsSave(Map<String, Object> paramMap) {
		normalizeRecipe(paramMap);
		Object recipeId = paramMap.get("recipe_id");
		if (recipeId == null || recipeId.toString().isBlank()) {
			Long existingRecipeId = menuMapper.RecipeId(paramMap);
			paramMap.put("recipe_id",
					existingRecipeId != null ? existingRecipeId : RECIPE_ID_SEQUENCE.incrementAndGet());
		}
		return menuMapper.IngredientsSave(paramMap);
	};

	// 거래처 레시피는 거래처 식재료 기준단위(거래처에서 추가한 식재료는 본사에 없다)
	private void normalizeAccountRecipe(Map<String, Object> row) {
		String base = menuMapper.accountIngredientBaseUnit(row);
		if (base == null)
			throw new IllegalArgumentException("식재료 기준단위를 확인해주세요.");
		QuantityUnits.recipe(row, base);
	}

	private void normalizeRecipe(Map<String, Object> row) {
		String base = menuMapper.ingredientBaseUnit(row);
		if (base == null)
			throw new IllegalArgumentException("식재료 기준단위를 확인해주세요.");
		QuantityUnits.recipe(row, base);
	}

	// 거래처 메뉴 저장
	public int AccountMenuSave(Map<String, Object> paramMap) {
		return menuMapper.AccountMenuSave(paramMap);
	};

	// 거래처 메뉴 식재료 저장
	public int AccountIngredientsSave(Map<String, Object> paramMap) {
		normalizeAccountRecipe(paramMap);
		return menuMapper.AccountIngredientsSave(paramMap);
	};

	// 거래처 식재료 저장
	public int AccountIngredientsMasterSave(Map<String, Object> paramMap) {
		return menuMapper.AccountIngredientsMasterSave(paramMap);
	};

	// 거래처 재고 최초 저장
	public int AccountInventorySave(Map<String, Object> paramMap) {
		return menuMapper.AccountInventorySave(paramMap);
	};

	// 거래처 메뉴 조회
	public List<Map<String, Object>> AccountMenuList(Map<String, Object> paramMap) {
		validateCostDate(paramMap);
		List<Map<String, Object>> resultList = new ArrayList<>();
		resultList = menuMapper.AccountMenuList(paramMap);
		return resultList;
	}

	// 거래처 식자재 조회
	public List<Map<String, Object>> AccountIngredientsList(Map<String, Object> paramMap) {
		List<Map<String, Object>> resultList = new ArrayList<>();
		resultList = menuMapper.AccountIngredientsList(paramMap);
		return resultList;
	}

	// 거래처 메뉴 연결 리스트 조회
	public List<Map<String, Object>> AccountDetailList(Map<String, Object> paramMap) {
		validateCostDate(paramMap);
		List<Map<String, Object>> resultList = new ArrayList<>();
		resultList = menuMapper.AccountDetailList(paramMap);
		// 식단표 불러오기는 본사 메뉴로 맞추고 저장할 때 거래처 메뉴로 복사하므로, 저장 전에는 본사 레시피로 보여준다
		Object account = paramMap.get("account_id");
		if (resultList.isEmpty() && account != null && !account.toString().isBlank())
			resultList = menuMapper.HqDetailListForAccount(paramMap);
		availability.enrich(resultList, paramMap, true);
		var origins = recipes.origins(paramMap);
		for (var row : resultList) {
			origins.stream().filter(o -> java.util.Objects.equals(o.get("menu_id"),row.get("menu_id")) && java.util.Objects.equals(o.get("ingredient_id"),row.get("ingredient_id")))
				.findFirst().ifPresent(o -> row.put("origin_name",o.get("origin_name")));
		}
		return resultList;
	}

	private void validateCostDate(Map<String, Object> params) {
		Object value = params.get("cost_date");
		if (value == null) return;
		try {
			java.time.LocalDate.parse(value.toString());
		} catch (java.time.format.DateTimeParseException ex) {
			throw new org.springframework.web.server.ResponseStatusException(
				org.springframework.http.HttpStatus.BAD_REQUEST, "원가 기준일은 YYYY-MM-DD 형식이어야 합니다.");
		}
	}

	/**
	 * 본사 메뉴의 거래처 기준 예상 1인 원가(식단표 편집기에서 본사 메뉴 선택용). 응답은 예전 한 쿼리와 같다:
	 * menu_id, menu_cost_complete(1/0), 다 계산되면 menu_cost_per_person(소수 4자리), 없으면 빠짐, menu_cost_reason('레시피 없음' 또는 '식재료: 단가 미등록, …').
	 * 2026-11-30: 레시피 3만 줄에 판가 하위 쿼리를 붙인 한 쿼리가 운영 MariaDB에서 60초를 넘겨(504) 단가 두 조회 + 레시피 줄 조회로 나눴다.
	 * 1인 원가 = 1인 사용량 × (거래처 식재료 단가 → 공급사 판가 → 본사 표준 단가 중 레시피 단위로 바꿀 수 있는 첫 값). 검토 필요 줄(review_flag≠0)은 단가 없음.
	 */
	/**
	 * 본사 식재료별 표준 단가 + 공급사 판가(price_unit, supplier_cost). 판가는 이 거래처 판가 사업장에서 파는,
	 * 이 식재료로 지정된 상품(ID 가장 작은 것)의 사업장 판가 → 공통 판가. 식재료마다 하위 쿼리로 찾지 않고 단계별로 한 번씩 조회한다(2026-11-30 운영 504).
	 */
	private Map<Object, Map<String, Object>> hqIngredientCosts(Map<String, Object> paramMap) {
		Map<Object, Map<String, Object>> costs = new HashMap<>();
		for (Map<String, Object> row : menuMapper.hqIngredientStandardCosts(paramMap))
			costs.put(row.get("ingredient_id"), new HashMap<>(row));
		List<Long> sites = menuMapper.hqAccountPriceSiteIds(paramMap);
		if (sites == null || sites.isEmpty())
			return costs;
		Map<String, Object> query = new HashMap<>(paramMap);
		query.put("price_site_ids", sites);
		Map<String, Object> productOfIngredient = new HashMap<>();
		for (Map<String, Object> row : menuMapper.hqIngredientPriceProducts(query))
			productOfIngredient.put(String.valueOf(row.get("ingredient_id")), row.get("price_product_id"));
		if (productOfIngredient.isEmpty())
			return costs;
		query.put("product_ids", new ArrayList<>(new java.util.LinkedHashSet<>(productOfIngredient.values())));
		Map<String, Map<String, Object>> productCosts = new HashMap<>();
		for (Map<String, Object> row : menuMapper.hqProductSupplierCosts(query))
			productCosts.put(String.valueOf(row.get("supplier_product_id")), row);
		costs.forEach((ingredientId, row) -> {
			Object product = productOfIngredient.get(String.valueOf(ingredientId));
			Map<String, Object> cost = product == null ? null : productCosts.get(String.valueOf(product));
			if (cost == null)
				return;
			if (cost.get("price_unit") != null)
				row.put("price_unit", cost.get("price_unit"));
			if (cost.get("supplier_cost") != null)
				row.put("supplier_cost", cost.get("supplier_cost"));
		});
		return costs;
	}

	public List<Map<String, Object>> HqMenuCosts(Map<String, Object> paramMap) {
		Object account = paramMap.get("account_id");
		if (account == null || account.toString().isBlank())
			throw new IllegalArgumentException("거래처 선택 요망");
		long started = System.currentTimeMillis();
		Map<Object, Map<String, Object>> accountCosts = new HashMap<>();
		for (Map<String, Object> row : menuMapper.hqAccountUnitCosts(paramMap))
			accountCosts.put(row.get("ingredient_id"), row);
		long accountDone = System.currentTimeMillis();
		Map<Object, Map<String, Object>> ingredientCosts = hqIngredientCosts(paramMap);

		long ingredientDone = System.currentTimeMillis();
		Map<Object, HqMenuCost> menus = new LinkedHashMap<>();
		for (Map<String, Object> line : menuMapper.hqMenuRecipeLines(paramMap)) {
			HqMenuCost menu = menus.computeIfAbsent(line.get("menu_id"), id -> new HqMenuCost());
			Object ingredientId = line.get("ingredient_id");
			if (ingredientId != null)
				menu.ingredientLines++;
			BigDecimal cost = hqLineCost(line, accountCosts.get(ingredientId), ingredientCosts.get(ingredientId));
			if (cost != null) {
				menu.costLines++;
				menu.sum = menu.sum.add(cost);
			} else if (line.get("ingredient_name") != null) {
				menu.missing.add(line.get("ingredient_name") + ": 단가 미등록");
			}
		}
		List<Map<String, Object>> result = new ArrayList<>(menus.size());
		menus.forEach((menuId, menu) -> {
			boolean complete = menu.ingredientLines > 0 && menu.costLines == menu.ingredientLines;
			Map<String, Object> row = new LinkedHashMap<>();
			row.put("menu_id", menuId);
			if (complete)
				row.put("menu_cost_per_person", menu.sum.setScale(4, RoundingMode.HALF_UP));
			row.put("menu_cost_complete", complete ? 1 : 0);
			if (menu.ingredientLines == 0)
				row.put("menu_cost_reason", "레시피 없음");
			else if (!menu.missing.isEmpty())
				row.put("menu_cost_reason", String.join(", ", menu.missing));
			result.add(row);
		});
		long finished = System.currentTimeMillis();
		// 운영에서 어느 조회가 느린지 보려고 남긴다(2026-11-30, 80초 걸림)
		log.info("HqMenuCosts account={} 거래처단가 {}ms({}건) 본사단가 {}ms({}건) 레시피·합계 {}ms(메뉴 {}건)", account,
				accountDone - started, accountCosts.size(), ingredientDone - accountDone, ingredientCosts.size(),
				finished - ingredientDone, result.size());
		return result;
	}

	private static final class HqMenuCost {
		int ingredientLines;
		int costLines;
		BigDecimal sum = BigDecimal.ZERO;
		final List<String> missing = new ArrayList<>();
	}

	/** 레시피 한 줄의 1인 원가. 거래처 식재료 단가 → 공급사 판가 → 본사 표준 단가(0보다 클 때) 중 단위를 바꿀 수 있는 첫 값 × 1인 사용량. */
	static BigDecimal hqLineCost(Map<String, Object> line, Map<String, Object> accountCost, Map<String, Object> ingredientCost) {
		Object flag = line.get("review_flag");
		BigDecimal qty = decimalOrNull(line.get("qty_per_person"));
		if (qty == null || !(flag instanceof Number number && number.intValue() == 0 || Boolean.FALSE.equals(flag)))
			return null;
		Object unit = line.get("base_unit");
		BigDecimal unitCost = null;
		if (accountCost != null)
			unitCost = converted(decimalOrNull(accountCost.get("unit_cost")), accountCost.get("base_unit"), unit);
		if (unitCost == null && ingredientCost != null)
			unitCost = converted(decimalOrNull(ingredientCost.get("supplier_cost")), ingredientCost.get("price_unit"), unit);
		if (unitCost == null && ingredientCost != null) {
			BigDecimal standard = decimalOrNull(ingredientCost.get("standard_unit_cost"));
			if (standard != null && standard.signum() > 0)
				unitCost = converted(standard, ingredientCost.get("base_unit"), unit);
		}
		return unitCost == null ? null : qty.multiply(unitCost);
	}

	/** MenuMapper.xml unitCostFactor와 같은 환산: 같은 단위 1, kg→g·l→ml 0.001, g→kg·ml→l 1000, 그 밖·단위 없음은 환산 불가(null). */
	static BigDecimal converted(BigDecimal cost, Object fromUnit, Object toUnit) {
		if (cost == null || fromUnit == null || toUnit == null)
			return null;
		String from = fromUnit.toString().toLowerCase(Locale.ROOT), to = toUnit.toString().toLowerCase(Locale.ROOT);
		if (from.equals(to))
			return cost;
		if (from.equals("kg") && to.equals("g") || from.equals("l") && to.equals("ml"))
			return cost.multiply(new BigDecimal("0.001"));
		if (from.equals("g") && to.equals("kg") || from.equals("ml") && to.equals("l"))
			return cost.multiply(new BigDecimal("1000"));
		return null;
	}

	private static BigDecimal decimalOrNull(Object value) {
		if (value == null)
			return null;
		if (value instanceof BigDecimal decimal)
			return decimal;
		return new BigDecimal(value.toString());
	}

	// 나만의 메뉴 조회 (본사 메뉴. 주인은 FavoriteOwner가 채운 favorite_owner_*)
	public List<Map<String, Object>> LikeMenuList(Map<String, Object> paramMap) {
		return menuMapper.LikeMenuList(paramMap);
	}

	// 나만의 메뉴 지정(like=Y)·해제(like=N). 이미 같은 상태여도 성공으로 본다.
	public int LikeMenuSave(Map<String, Object> paramMap) {
		Object menuId = paramMap.get("menu_id");
		if (menuId == null || menuId.toString().isBlank())
			throw new IllegalArgumentException("메뉴 선택 요망");
		if ("N".equals(String.valueOf(paramMap.get("like"))))
			menuMapper.LikeMenuDelete(paramMap);
		else
			menuMapper.LikeMenuSave(paramMap);
		return 1;
	}

	@Transactional
	public int RecipeSave(Map<String, Object> recipeInfo, List<Map<String, Object>> imageList,
			List<Map<String, Object>> videoList) {
		menuMapper.RecipeImageDelete(recipeInfo);
		menuMapper.RecipeVideoDelete(recipeInfo);
		menuMapper.RecipeInfoDelete(recipeInfo);

		int result = menuMapper.RecipeInfoSave(recipeInfo);

		if (imageList != null) {
			for (Map<String, Object> image : imageList) {
				menuMapper.RecipeImageSave(image);
			}
		}

		if (videoList != null) {
			for (Map<String, Object> video : videoList) {
				menuMapper.RecipeVideoSave(video);
			}
		}

		return result;
	};

	// 레시피 조회
	public List<Map<String, Object>> RecipeList(Map<String, Object> paramMap) {
		List<Map<String, Object>> resultList = new ArrayList<>();
		resultList = menuMapper.RecipeList(paramMap);
		return resultList;
	}

	// 이미지 조회
	public List<Map<String, Object>> ImageList(Map<String, Object> paramMap) {
		List<Map<String, Object>> resultList = new ArrayList<>();
		resultList = menuMapper.ImageList(paramMap);
		return resultList;
	}

	// 비디오 조회
	public List<Map<String, Object>> VideoList(Map<String, Object> paramMap) {
		List<Map<String, Object>> resultList = new ArrayList<>();
		resultList = menuMapper.VideoList(paramMap);
		return resultList;
	}
}
